package app.vitranslator.phone.ui

import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.vitranslator.phone.App
import app.vitranslator.phone.R
import org.json.JSONArray
import org.json.JSONObject

/** The fonts bundled with the shared core (the desktop's BUNDLED_FONTS, SIL Open Font License): the core's settings schema. */
object Fonts {
    /** the core's own list (fontList), read once */
    private val core: List<String> by lazy {
        try {
            App.core.fontList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** name, what it's good for, its file */
    private val bundled get() = Schema.list("fonts")

    fun options(withDefault: String?): List<Pair<String, String>> {
        val o = mutableListOf<Pair<String, String>>()
        if (withDefault != null) o += "" to withDefault
        o += (Kit.GROUP + "bundled") to T("Included with the app")
        for (f in bundled) o += f.optString("name") to "${f.optString("name")} — ${T(f.optString("note"))}"
        // (any other font the core bundles)
        for (n in core) if (bundled.none { it.optString("name") == n }) o += n to n
        return o
    }

    /** a font's look ("Noto Sans Arabic" is drawn from "Noto Sans Arabic Medium"'s file too) */
    fun face(k: Kit, name: String): Typeface? {
        if (name.isEmpty()) return null
        val f = bundled.firstOrNull { name.startsWith(it.optString("name")) || it.optString("name").startsWith(name) } ?: return null
        return f.optString("file").takeIf { it.isNotEmpty() }?.let { k.font(it) }
    }
}

// ------------------------------------------------------------------------------------- Game profile

/**
 * Game profile: a game's read areas, how its translations look, and the game pages it translates.
 * Built-in profiles can't be changed: make a copy to adjust one (as the desktop).
 */
class ProfilePanel(h: Host) : Panel(h) {
    override fun refresh() {
        view.removeAllViews()
        add(k.h3(T("Game profile")))
        add(k.muted(T("A profile holds a game's read areas, how its translations look, and the game's own pages it translates. Built-in profiles can't be changed: make a copy to adjust one.")))
        val p = cfg.activeProfile() ?: return
        val opts = mutableListOf<Pair<String, String>>()
        opts += (Kit.GROUP + "b") to T("Built-in")
        cfg.builtins().forEach { opts += it.optString("id") to it.optString("name") }
        if (cfg.profiles().isNotEmpty()) {
            opts += (Kit.GROUP + "m") to T("Your profiles")
            cfg.profiles().forEach { opts += it.optString("id") to it.optString("name") }
        }
        add(k.field(T("Profile in use"), k.select(opts, p.optString("id")) {
            cfg.useProfile(it)
            h.rerender()
        }))
        val builtin = cfg.isBuiltin(p)
        val nameRow = if (builtin) {
            k.row(k.grow(k.text(p.optString("name"), k.base + 0.5f, k.text, k.bold)), k.badge(T("Built-in")))
        } else {
            k.row(k.grow(k.input(p.optString("name")) { cfg.renameProfile(it) }), k.badge(T("Yours"), true))
        }
        val actions = k.row(k.button(T("Make a copy")) {
            cfg.copyProfile(cfg.activeProfile()!!)
            h.rerender()
        })
        if (!builtin) actions.addView(k.button(T("Delete"), danger = true) {
            k.ask(T("Delete the profile “{name}”? This can't be undone.", "name" to p.optString("name")), T("Delete")) {
                cfg.deleteProfile(p)
                h.rerender()
            }
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = k.dp(8) })
        add(k.card(14,
            nameRow,
            k.muted(T("For {game} · {n} read area(s)", "game" to cfg.gameName(p.optString("game")), "n" to (p.optJSONArray("areas")?.length() ?: 0)), small = true).apply { setPadding(0, k.dp(8), 0, 0) },
            k.gap(12), actions,
        ).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
        add(k.muted(
            if (builtin) T("Built-in profiles get updates for the game automatically. A copy keeps your changes and stays yours.")
            else T("Your changes to read areas, text style and game pages are saved in this profile."), small = true,
        ).apply { setPadding(0, k.dp(10), 0, 0) })
        // how translations look (every profile, your own too: a copy kept the look it was copied with, and had nowhere
        // to change it)
        run {
            add(k.h3(T("How translations look")))
            val cover = cfg.coverLook()
            for ((on, label) in listOf(false to T("Above the game's text"), true to T("Over the game's text, on a black box that hides it"))) {
                add(k.card(12, k.switch(label, cover == on) {
                    if (it != (cover == on)) {
                        cfg.setCoverLook(if (it) on else !on)
                        h.rerender()
                    }
                }).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(8) } })
                // (under "Above the game's text", while it's the look: the translation following the game's lines)
                if (!on && !cover) {
                    add(k.card(12, k.switch(T("Follow the game's lines up and down"), cfg.followLook()) {
                        cfg.setFollowLook(it)
                    }).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(4); marginStart = k.dp(16) } })
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------- Read areas

/**
 * Read areas: each area is read separately; its translation's place, font, background, size and
 * text style; its position as percentages of the picture (or drag it in the picture above).
 */
class AreasPanel(h: Host) : Panel(h) {
    private val preview = PreviewView(k, cfg)
    private var selected: String? = null
    private val list = k.column()
    private var showSample = true
    private var sample = "هذا نص تجريبي لمعاينة شكل الترجمة على الشاشة"
    private val styleOpen = HashSet<String>()

    init {
        preview.moved = { a ->
            cfg.touched("areas")
            numbers[a.optString("id")]?.invoke()
        }
        preview.tapped = { id ->
            selected = id
            drawList()
        }
        // (its card then shows the custom position)
        preview.madeCustom = { drawList() }
        preview.editAreas = true
    }

    /** an area's percentage fields, refreshed when it is dragged */
    private val numbers = HashMap<String, () -> Unit>()

    override fun refresh() {
        view.removeAllViews()
        lockNote()?.let { add(it) }
        add(k.h3(T("Read areas")))
        add(k.muted(T("Each area is read separately. Position and size are a percentage of the window, so they stay right if the window is resized.")))
        // the picture with the areas: drag a box to move it, its corner to resize
        // (the same preview each time: out of the last refresh's stage first, or adding it again
        // throws "The specified child already has a parent", as a header switch did here)
        (preview.parent as? android.view.ViewGroup)?.removeView(preview)
        val stage = FrameLayout(h.act).apply {
            background = k.round(k.stage, 12, k.line)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(preview, FrameLayout.LayoutParams(-1, -2))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
        }
        add(stage)
        if (!cfg.locked()) add(k.muted(T("Drag a box to move it, drag its corners to resize."), small = true).apply { setPadding(0, k.dp(6), 0, 0) })
        add(k.check(T("Show sample text"), showSample) {
            showSample = it
            preview.sample = if (it) sample else null
        })
        preview.sample = if (showSample) sample else null
        preview.rtl = App.core.languages().firstOrNull { it.code == cfg.str("target_lang", "ar") }?.rtl ?: true
        if (selected == null) selected = cfg.areas().optJSONObject(0)?.optString("id")
        preview.selected = selected
        add(list)
        drawList()
        add(k.button(T("＋ Add read area"), primary = true) { addArea() }.apply {
            isEnabled = !cfg.locked()
            alpha = if (cfg.locked()) 0.45f else 1f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(14) }
        })
    }

    private fun drawList() {
        list.removeAllViews()
        numbers.clear()
        preview.selected = selected
        val areas = cfg.areas()
        // (not the game's parts the app reads by itself, GTA VI's help box: switched in Game pages)
        for (i in 0 until areas.length()) areas.getJSONObject(i).takeIf { !it.optBoolean("unlisted") }?.let { list.addView(areaCard(it)) }
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(top) }

    private fun areaCard(a: JSONObject): View {
        val locked = cfg.locked()
        val id = a.optString("id")
        val sel = id == selected
        val card = k.card(12).apply {
            background = k.round(k.panel, 14, if (sel) k.accentUi else k.line, if (sel) 1.5 else 1)
            layoutParams = lp(12)
            setOnClickListener {
                if (selected != id) {
                    selected = id
                    drawList()
                }
            }
        }
        fun changed() {
            cfg.touched("areas")
            preview.invalidate()
        }
        // read or not (the player's own choice, even with a built-in profile), its name, delete
        val en = k.switch("", a.optBoolean("enabled", true), small = true) {
            a.put("enabled", it)
            cfg.setShown("area", id, it)
            changed()
        }
        val name = if (locked) k.text(a.optString("name"), k.base, k.text, k.bold) else k.input(a.optString("name")) {
            a.put("name", it)
            changed()
        }
        val head = k.row(en.apply { layoutParams = LinearLayout.LayoutParams(k.dp(52), -2) }, k.grow(name), gap = 6)
        if (!locked) head.addView(k.iconButton(R.drawable.ic_trash, T("Delete")) {
            k.ask(T("Delete the read area \"{name}\"?", "name" to a.optString("name")), T("Delete")) {
                val keep = JSONArray()
                val areas = cfg.areas()
                for (i in 0 until areas.length()) if (areas.getJSONObject(i) !== a) keep.put(areas.get(i))
                cfg.c.put("areas", keep)
                cfg.touched("areas")
                drawList()
                preview.invalidate()
            }
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginStart = k.dp(8) })
        card.addView(head)
        if (!sel) {
            card.addView(k.muted(T("Translation: {where}", "where" to (Schema.options("placements").firstOrNull { it.first == a.optString("placement") }?.second ?: "")), small = true).apply { setPadding(0, k.dp(6), 0, 0) })
            return card
        }
        val ctl = ArrayList<View>()
        fun c(v: View) = v.also { ctl.add(it); card.addView(it) }

        c(k.field(T("Translation"), k.select(Schema.options("placements").map { it.first to T("Translation: {where}", "where" to it.second) }, a.optString("placement", "over")) { v ->
            if (v == "custom") toCustom(a) else a.put("placement", v)
            changed()
            drawList()
        }))
        val st = Cfg.styleOf(a, cfg.style())
        c(k.field(T("Font"), k.select(Fonts.options(T("Main font ({font})", "font" to st.optString("font_family"))), a.optString("font_family"), T("Font"), { Fonts.face(k, it) }) {
            a.put("font_family", it)
            changed()
        }))
        c(k.field(T("Background"), k.select(Schema.options("backgrounds"), a.optString("background")) {
            a.put("background", it)
            changed()
        }))
        // (the player's own, even with a built-in profile: not one of the area's controls)
        readerField(k, cfg, listOf("area:$id"))?.let { card.addView(it) }
        c(k.check(T("Only text centred in the picture (subtitles)"), a.optBoolean("centered_only")) {
            a.put("centered_only", it)
            changed()
        })
        val sizeField = k.field(if (a.optBoolean("match_size", true)) T("Fine-tune") else T("Text size"),
            k.slider(0.5f, 2f, 0.05f, a.optDouble("font_scale", 1.0).toFloat(), { "${Math.round(it * 100)}%" }) {
                a.put("font_scale", Math.round(it * 100) / 100.0)
                changed()
            })
        c(sizeField)
        // (the slider's name: the game's size fine-tuned while matching it, the text's own size otherwise)
        val sizeLabel = { (sizeField.getChildAt(0) as? android.widget.TextView)?.text = if (a.optBoolean("match_size", true)) T("Fine-tune") else T("Text size") }
        // its text style (the profile's until changed here)
        val open = id in styleOpen
        val styleHead = k.row(k.icon(R.drawable.ic_chevron, k.muted, 14).apply { rotation = if (open) 90f else 0f }, k.text(T("Text style"), k.base - 0.5f, k.text, k.bold), gap = 6).apply {
            setPadding(0, k.dp(12), 0, k.dp(4))
            setOnClickListener {
                if (open) styleOpen.remove(id) else styleOpen.add(id)
                drawList()
            }
        }
        card.addView(styleHead)
        if (open) styleForm(a, card, ctl, sizeLabel)

        card.addView(k.label(T("Read area")).apply { setPadding(0, k.dp(14), 0, 0) })
        c(posGrid(a, listOf("x", "y", "w", "h")))
        if (a.optString("placement") != "custom") {
            c(k.field(T("Text sits"), k.select(Schema.options("text_pos"), a.optString("text_pos")) {
                a.put("text_pos", it)
                changed()
            }))
        } else {
            card.addView(k.label(T("Translation region")).apply { setPadding(0, k.dp(14), 0, 0) })
            c(posGrid(a, listOf("out_x", "out_y", "out_w", "out_h")))
            c(k.row(
                k.grow(k.select(Schema.options("valign"), a.optString("out_valign", "bottom")) {
                    a.put("out_valign", it)
                    changed()
                }),
                k.grow(k.select(Schema.options("halign"), a.optString("out_halign", "center")) {
                    a.put("out_halign", it)
                    changed()
                }),
            ).apply { layoutParams = lp(8) })
        }
        if (locked) for (v in ctl) disable(v)
        fxForm(id, card)
        return card
    }

    /** How the area's translation comes on screen (the desktop's fxFields; the core's settings schema): the player's
     *  own, a built-in profile's areas too. An item for one look of the profile is greyed out with the other, with its note. */
    private fun fxForm(id: String, card: LinearLayout) {
        val fx = cfg.fxOf(id)
        val cover = cfg.coverLook()
        card.addView(k.label(T("Showing the translation")).apply { setPadding(0, k.dp(14), 0, 0) })
        for (i in Schema.items("fx")) {
            val look = i.optString("look")
            val off = (look == "cover" && !cover) || (look == "above" && cover)
            card.addView(k.item(i, { fx.opt(it) }) { key, v ->
                cfg.setFx(id, key, v)
                preview.invalidate()
            }.apply { if (off) disable(this) })
            if (off) i.optString("off_note").takeIf { it.isNotEmpty() }?.let { card.addView(k.muted(T(it), small = true)) }
        }
    }

    /** Four percentage fields for a rectangle kept as fractions (the desktop's posGrid). */
    private fun posGrid(a: JSONObject, keys: List<String>): View {
        val labels = Schema.strings("pos_labels").ifEmpty { listOf("Left %", "Top %", "Width %", "Height %") }
        val row = k.row(gap = 6)
        val edits = ArrayList<android.widget.EditText>()
        keys.forEachIndexed { i, key ->
            val e = k.input(String.format(java.util.Locale.ROOT, "%.1f", a.optDouble(key) * 100), number = true, ltr = true) {}
            e.setOnFocusChangeListener { _, has ->
                if (has) return@setOnFocusChangeListener
                val v = e.text.toString().toDoubleOrNull() ?: return@setOnFocusChangeListener
                val min = if (i >= 2) 0.02 else 0.0
                a.put(key, Math.round((v / 100).coerceIn(min, 1.0) * 10000) / 10000.0)
                if (a.optDouble(keys[0]) + a.optDouble(keys[2]) > 1) a.put(keys[2], 1 - a.optDouble(keys[0]))
                if (a.optDouble(keys[1]) + a.optDouble(keys[3]) > 1) a.put(keys[3], 1 - a.optDouble(keys[1]))
                cfg.touched("areas")
                preview.invalidate()
            }
            edits += e
            row.addView(k.grow(k.column(k.text(T(labels[i]), k.base - 3f, k.muted, k.bold).apply { setPadding(0, 0, 0, k.dp(3)) }, e)))
        }
        if (keys[0] == "x") numbers[a.optString("id")] = {
            keys.forEachIndexed { i, key -> edits[i].setText(String.format(java.util.Locale.ROOT, "%.1f", a.optDouble(key) * 100)) }
        }
        return row.apply { layoutParams = lp(6) }
    }

    /** The desktop's STYLE_FIELDS for one area (the core's settings schema): its own style from its first change on. */
    private fun styleForm(a: JSONObject, card: LinearLayout, ctl: ArrayList<View>, sizeLabel: () -> Unit) {
        val s = Cfg.styleOf(a, cfg.style())
        fun set(key: String, v: Any) {
            if (!a.has("style") || a.isNull("style")) a.put("style", Cfg.clone(cfg.style()))
            a.getJSONObject("style").put(key, v)
            cfg.touched("areas")
            preview.invalidate()
        }
        fun c(v: View) = v.also { ctl.add(it); card.addView(it) }
        // "Match the game's text size" just above the text size; a size picked there unticks it (the size picked is the
        // one used from then on)
        var match: SwitchRow? = null
        for (i in Schema.items("style")) {
            if (i.optString("key") == "font_size") {
                match = k.check(T("Match the game's text size"), a.optBoolean("match_size", true)) {
                    a.put("match_size", it)
                    cfg.touched("areas")
                    preview.invalidate()
                    sizeLabel()
                }
                c(match)
            }
            c(k.item(i, { if (s.has(it) && !s.isNull(it)) s.opt(it) else null }) { key, v ->
                if (key == "font_size" && a.optBoolean("match_size", true)) {
                    a.put("match_size", false)
                    match?.set(false)
                    sizeLabel()
                }
                set(key, v)
            })
        }
        if (a.has("style") && !a.isNull("style")) {
            c(k.button(T("Reset to defaults")) {
                a.put("style", org.json.JSONObject.NULL)
                cfg.touched("areas")
                drawList()
                preview.invalidate()
            }.apply { layoutParams = lp(10) })
        }
    }

    /** "Custom position": its region starts where the translation is now (over the area). */
    private fun toCustom(a: JSONObject) {
        a.put("placement", "custom")
        if (!a.has("out_w") || a.optDouble("out_w") <= 0) {
            a.put("out_x", a.optDouble("x")).put("out_y", (a.optDouble("y") - 0.15).coerceAtLeast(0.0)).put("out_w", a.optDouble("w")).put("out_h", 0.15)
                .put("out_valign", "bottom").put("out_halign", "center")
        }
    }

    private fun addArea() {
        if (cfg.locked()) return
        val id = "area_${java.lang.Long.toString(System.currentTimeMillis(), 36)}"
        cfg.areas().put(
            JSONObject().put("id", id).put("name", T("Area {n}", "n" to cfg.areas().length() + 1)).put("enabled", true)
                .put("x", 0.35).put("y", 0.4).put("w", 0.3).put("h", 0.12).put("placement", "above").put("font_scale", 1).put("font_family", "")
                .put("out_x", 0.35).put("out_y", 0.25).put("out_w", 0.3).put("out_h", 0.15).put("out_valign", "bottom").put("out_halign", "center"),
        )
        selected = id
        cfg.touched("areas")
        drawList()
        preview.invalidate()
    }

}

// ------------------------------------------------------------------------------------- Game pages

/**
 * What's translated (Game pages): the name and the note of each switch the core lists for a game (page_options
 * "groups"; GTA VI's: the phone, the pause menu, the help and notices).
 */
/** What's translated: the headings the core's switches go under ("group"), in their order, and each switch's name and
 *  note (the core's settings schema; the desktop's CONTENT_GROUPS and CONTENT_TEXT) */
private fun contentGroups() = Schema.list("content_groups").map { it.optString("id") to it.optString("title") }
private fun contentText(id: String) = Schema.obj("content_switches").optJSONObject(id)

/**
 * The text reader for one item's things ("area:<id>", "page:<switch id>", "chat", "bubble"): the phone's reader or
 * PaddleOCR, saved in config.json's `readers`. Null where this build has only the phone's reader, or nothing to read.
 */
fun readerField(k: Kit, cfg: Cfg, keys: List<String>): View? {
    val r = Schema.readers ?: return null
    if (keys.isEmpty()) return null
    val paddle = r.optJSONArray("paddle_by_default")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
    val cur = cfg.c.optJSONObject("readers")?.optString(keys[0]).takeUnless { it.isNullOrEmpty() } ?: if (keys[0] in paddle) "paddle" else "system"
    return k.field(T(r.optString("label")), k.select(Schema.options(r.optJSONArray("options")), cur) { v ->
        val m = cfg.c.optJSONObject("readers") ?: JSONObject().also { cfg.c.put("readers", it) }
        for (key in keys) m.put(key, v)
        cfg.touched("readers")
    })
}

/** Game pages: the game's own pages that get a hand-made translation, in the game's look. */
class PagesPanel(h: Host) : Panel(h) {
    override fun refresh() {
        view.removeAllViews()
        lockNote()?.let { add(it) }
        add(k.h3(T("Game pages")))
        add(k.muted(T("The game's own pages that get a hand-made translation, in the game's look.")))
        val game = cfg.profileGame()
        val box = k.column()
        add(box)
        // (an older core's one switch for how the pages are read; a newer one has a text reader on each item)
        if (Schema.readers == null && Schema.items("pages_reader").isNotEmpty()) {
            add(k.section(T("Reading the pages")))
            configItems("pages_reader")
        }
        h.io {
            val script = try {
                App.core.pageOptions(game)?.let { JSONObject(it) }
            } catch (e: Exception) {
                null
            }
            h.ui { draw(box, script, game) }
        }
    }

    private fun scriptText(v: Any?): String = when (v) {
        is String -> v
        is JSONObject -> v.optString(T.code).ifEmpty { v.optString("en") }.ifEmpty { v.keys().asSequence().firstOrNull()?.let { v.optString(it) } ?: "" }
        else -> ""
    }

    private fun draw(box: LinearLayout, script: JSONObject?, game: String) {
        box.removeAllViews()
        val groups = script?.optJSONArray("groups")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }?.filter { contentText(it.optString("id")) != null && contentGroups().any { h -> h.first == it.optString("group") } } ?: emptyList()
        // (GTA VI's phone in the hand — its WhatUp chats translated on a second phone beside it: shown or not, the
        // player's, whatever the profile; with a core that lists What's translated, it's one of those switches)
        if (game == "gta6" && groups.isEmpty()) {
            val card = k.card(12, k.switch(T("Phone translations"), cfg.bool("phone_text", true)) { cfg.put("phone_text", it) })
            card.addView(k.muted(T("The phone's WhatUp chats, translated on a second phone beside it."), small = true))
            card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
            box.addView(card)
        }
        val pages = script?.optJSONArray("pages")
        if (script == null || pages == null || pages.length() == 0) {
            box.addView(k.callout(
                if (script == null) T("The game pages' switches come to the phone app with an update. The pages themselves are translated as on the PC.")
                else T("{game}'s own pages aren't known yet, so none are translated for now. Subtitles and the read areas work as usual.", "game" to cfg.gameName(game)),
            ).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
            if (script == null) fontsCard(box)
            return
        }
        val o = cfg.profileOpts()
        val more = o.optJSONObject("more") ?: JSONObject().also { o.put("more", it) }
        val options = script.optJSONArray("options") ?: JSONArray()
        if (groups.isNotEmpty()) contentCard(box, groups, options, more, script, game)
        val covered = groups.flatMap { g -> g.optJSONArray("pages")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList() }.toSet()
        for (i in 0 until options.length()) {
            val opt = options.getJSONObject(i)
            val id = opt.optString("id")
            if (id in covered) continue // (one of What's translated above)
            val on = optionOn(options, more, id)
            val card = k.card(12,
                k.switch(scriptText(opt.opt("name")).ifEmpty { id }, on) {
                    more.put(id, it)
                    cfg.setShown("page", id, it)
                    cfg.touched("profile_opts")
                })
            scriptText(opt.opt("about")).takeIf { it.isNotEmpty() }?.let { card.addView(k.muted(it, small = true)) }
            readerField(k, cfg, listOf("page:$id"))?.let { card.addView(it) }
            card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(10) }
            box.addView(card)
        }
        fontsCard(box)
    }

    /**
     * What's translated: the dialogue always; each of the game's switches (the core's list, page_options "groups")
     * stands for read areas, pages of the game and the phone, shown on when any of them is on and switching them
     * all; "Dialogue only" turns them and the game's other page switches off.
     */
    private fun contentCard(box: LinearLayout, groups: List<JSONObject>, options: JSONArray, more: JSONObject, script: JSONObject, game: String) {
        fun strings(g: JSONObject, key: String) = g.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        val areas = cfg.areas()
        fun areaOn(id: String) = (0 until areas.length()).any { areas.getJSONObject(it).let { a -> a.optString("id") == id && a.optBoolean("enabled", true) } }
        // each switch is one thing: a setting (the phone's), read areas, or pages of the game
        fun groupOn(g: JSONObject): Boolean {
            val setting = g.optString("setting")
            // (the message bubble: as the phone in settings from before its own switch)
            if (setting == "phone_bubble") return cfg.bool("phone_bubble", cfg.bool("phone_text", true))
            if (setting.isNotEmpty()) return cfg.bool(setting, true)
            val ids = strings(g, "areas")
            if (ids.isNotEmpty()) return ids.any(::areaOn)
            return strings(g, "pages").any { optionOn(options, more, it) }
        }
        fun setGroup(g: JSONObject, on: Boolean) {
            g.optString("setting").takeIf { it.isNotEmpty() }?.let { cfg.put(it, on) }
            val ids = strings(g, "areas")
            for (i in 0 until areas.length()) areas.getJSONObject(i).takeIf { it.optString("id") in ids }?.let {
                it.put("enabled", on)
                cfg.setShown("area", it.optString("id"), on)
            }
            for (id in strings(g, "pages")) {
                more.put(id, on)
                cfg.setShown("page", id, on)
            }
            cfg.touched("areas", "profile_opts")
        }
        val card = k.card(12, k.text(T("What's translated"), k.base, k.text, k.bold))
        val dialogue = k.switch(T("Dialogue and subtitles"), true) {}.apply { isEnabled = false }
        card.addView(dialogue)
        card.addView(k.muted(T("Always translated."), small = true))
        // the switches under their headings
        for ((heading, title) in contentGroups()) {
            val under = groups.filter { it.optString("group") == heading }
            if (under.isEmpty()) continue
            card.addView(k.text(T(title), k.base, k.text, k.bold).apply { setPadding(0, k.dp(14), 0, 0) })
            for (g in under) {
                val words = contentText(g.optString("id")) ?: continue
                card.addView(k.switch(T(words.optString("name")), groupOn(g)) { setGroup(g, it) })
                card.addView(k.muted(T(words.optString("about")), small = true))
                // (what its text reader is for: its pages, its read areas, or the phone's chats or message bubble)
                val setting = g.optString("setting")
                val keys = when (setting) {
                    "phone_text" -> listOf("chat")
                    "phone_bubble" -> listOf("bubble")
                    "" -> strings(g, "areas").map { "area:$it" } + strings(g, "pages").map { "page:$it" }
                    else -> emptyList()
                }
                readerField(k, cfg, keys)?.let { card.addView(it) }
                Schema.obj("notice_display").optJSONObject(g.optString("id"))?.let { item ->
                    val control = JSONObject(item.toString()).put("label", h.act.getString(R.string.notice_minimum_display))
                    card.addView(k.item(control, { key -> cfg.num(key, item.optDouble("default")) }) { key, value ->
                        cfg.put(key, value)
                    })
                }
            }
        }
        card.addView(k.button(T("Dialogue only")) {
            for (g in groups) setGroup(g, false)
            for (i in 0 until options.length()) {
                val id = options.getJSONObject(i).optString("id")
                more.put(id, false)
                cfg.setShown("page", id, false)
            }
            cfg.touched("profile_opts")
            draw(box, script, game)
        }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(12) } })
        card.addView(k.muted(T("Turns off everything here except the dialogue and subtitles."), small = true).apply { setPadding(0, k.dp(6), 0, 0) })
        card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
        box.addView(card)
    }

    /**
     * A page switch as the profile has it: as set; else, one split from an older switch ("inherits"), as that one
     * is (down the chain, a few at most: the map's index from the map, the map from the pause menu); else the
     * script's default (the core's pagescript::option_on).
     */
    private fun optionOn(options: JSONArray, more: JSONObject, id: String, depth: Int = 0): Boolean {
        if (more.has(id)) return more.optBoolean(id)
        val opt = (0 until options.length()).map { options.getJSONObject(it) }.firstOrNull { it.optString("id") == id } ?: return false
        val old = opt.optString("inherits")
        if (old.isNotEmpty() && old != id && depth < 4) {
            if ((0 until options.length()).any { options.getJSONObject(it).optString("id") == old }) return optionOn(options, more, old, depth + 1)
            if (more.has(old)) return more.optBoolean(old)
        }
        return opt.optBoolean("on")
    }

    private fun fontsCard(box: LinearLayout) {
        val o = cfg.profileOpts()
        val title = k.select(Fonts.options(null), o.optString("title_font", "Lalezar"), T("Title font"), { Fonts.face(k, it) }) {
            o.put("title_font", it)
            cfg.touched("profile_opts")
        }
        val text = k.select(Fonts.options(null), o.optString("text_font", "Tajawal"), T("Reason and button font"), { Fonts.face(k, it) }) {
            o.put("text_font", it)
            cfg.touched("profile_opts")
        }
        val card = k.card(12, k.field(T("Title font"), title), k.field(T("Reason and button font"), text))
        if (cfg.locked()) for (v in listOf(title, text)) {
            v.isEnabled = false
            v.alpha = 0.5f
        }
        card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(10) }
        box.addView(card)
    }
}
