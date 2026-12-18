package com.coveplayer.client

import android.app.Activity
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coveplayer.core.Video
import com.coveplayer.tv.lite.R
import com.squareup.picasso.OkHttp3Downloader
import com.squareup.picasso.Picasso

class MainActivity : Activity() {
    private lateinit var browser: Browser
    private var current: Library? = null
    private lateinit var status: TextView
    private lateinit var login: View
    private lateinit var shelf: RecyclerView
    private lateinit var server: EditText
    private var client: okhttp3.OkHttpClient? = null
    private var images: Picasso? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        status = findViewById(R.id.status)
        login = findViewById(R.id.login)
        login.visibility = View.GONE
        shelf = findViewById(R.id.shelf)
        shelf.layoutManager = GridLayoutManager(this, (resources.configuration.screenWidthDp / 146).coerceIn(3, 7))
        server = findViewById(R.id.server)
        val name = findViewById<EditText>(R.id.name)
        val password = findViewById<EditText>(R.id.password)
        browser = Browser(this, ::needsBaselineAvc) { library, message ->
            status.text = message
            if (!browser.restoring && (library !== current || library == null && login.visibility != View.VISIBLE)) {
                current = library
                server.text.clear()
                name.text.clear()
                password.text.clear()
                display(library)
            }
        }
        findViewById<View>(R.id.submit).setOnClickListener {
            browser.login(server.text.toString(), name.text.toString(), password.text.toString())
        }
        findViewById<View>(R.id.accounts).setOnClickListener { browser.chooseAccount() }
        buttons(R.id.nav, browser.navigation())
        browser.restore()
    }

    private fun buttons(container: Int, actions: List<Pair<String, () -> Unit>>): LinearLayout {
        val row = findViewById<LinearLayout>(container)
        row.removeAllViews()
        val unit = resources.displayMetrics.density
        for ((label, action) in actions) {
            val button = TextView(this).apply {
                text = label
                setBackgroundResource(R.drawable.focus)
                setTextColor(-1)
                textSize = 16f
                gravity = Gravity.CENTER
                val padding = (14 * unit).toInt()
                setPadding(padding, 0, padding, 0)
                isFocusable = true
                setOnClickListener { action() }
            }
            row.addView(button, LinearLayout.LayoutParams(-2, (44 * unit).toInt()).apply {
                setMargins((5 * unit).toInt(), (6 * unit).toInt(), 0, (6 * unit).toInt())
            })
        }
        return row
    }

    private fun display(library: Library?) {
        shelf.adapter = null
        if (library == null || library.images !== client) {
            images?.shutdown()
            images = null
            client = library?.images
        }
        val tools = findViewById<View>(R.id.tools)
        if (library == null) {
            shelf.visibility = View.GONE
            tools.visibility = View.GONE
            login.visibility = View.VISIBLE
            server.requestFocusFromTouch()
            return
        }
        if (login.hasFocus()) login.clearFocus()
        login.visibility = View.GONE
        tools.visibility = View.VISIBLE
        val loader = images ?: Picasso.Builder(this).downloader(OkHttp3Downloader(library.images)).build()
        images = loader
        library.row = 0
        val actions = buttons(R.id.actions, browser.actions(library))
        val item = library.item
        val account = library.server.account
        val cover = findViewById<ImageView>(R.id.cover)
        cover.visibility = if (item == null) View.GONE else View.VISIBLE
        if (item != null) loader.load(item.poster).resize(320, 216).centerInside().into(cover)
        findViewById<TextView>(R.id.heading).text = if (library.query.home) "最近添加" else library.query.title
        findViewById<TextView>(R.id.description).apply {
            text = when {
                item != null -> listOf(item.metadata, item.overview).filter { it.isNotBlank() }.joinToString("\n")
                library.query.settings -> "${account.name}   ·   ${account.address}"
                else -> ""
            }
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        shelf.visibility = if (library.videos.isEmpty()) View.GONE else View.VISIBLE
        shelf.adapter = Videos(library.videos, loader, {
            library.focus = it
            library.cardSelected = true
        }, browser::select)
        val index = library.focus.coerceIn(0, library.videos.lastIndex.coerceAtLeast(0))
        shelf.scrollToPosition(index)
        // 列表完成布局后才能按原位置找到实际卡片，尤其是冷启动和跨页返回。
        tools.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                tools.viewTreeObserver.removeOnPreDrawListener(this)
                if (library !== current) return true
                val card = shelf.layoutManager?.findViewByPosition(index)
                val action = actions.getChildAt(0)
                val target = if (item != null && !library.cardSelected) action else card ?: action
                val initial = target ?: findViewById<LinearLayout>(R.id.nav).getChildAt(0)
                initial.isFocusableInTouchMode = true
                initial.requestFocus()
                return true
            }
        })
    }

    @Deprecated("兼容 API 17 的返回键入口")
    override fun onBackPressed() = browser.back()

    override fun onStart() {
        super.onStart()
        browser.start()
    }

    override fun onStop() {
        browser.stop()
        super.onStop()
    }

    override fun onDestroy() {
        images?.shutdown()
        super.onDestroy()
    }
}

private class Videos(private val videos: List<Video>, private val loader: Picasso,
                     private val focus: (Int) -> Unit,
                     private val play: (Video) -> Unit) : RecyclerView.Adapter<Videos.Holder>() {
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.poster)
        val title: TextView = view.findViewById(R.id.title)
    }

    override fun getItemCount() = videos.size

    override fun onCreateViewHolder(parent: ViewGroup, type: Int): Holder {
        return Holder(LayoutInflater.from(parent.context).inflate(R.layout.video, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val video = videos[position]
        holder.title.text = (if (video.favorite) "★ " else if (video.positionMs > 0) "续看 · " else if (video.played) "✓ " else "") + video.title
        loader.load(video.poster).resize(240, 360).centerCrop()
            .error(android.R.drawable.ic_menu_report_image).into(holder.poster)
        holder.itemView.setOnFocusChangeListener { _, active -> if (active) focus(position) }
        holder.itemView.setOnClickListener { play(video) }
    }
}
