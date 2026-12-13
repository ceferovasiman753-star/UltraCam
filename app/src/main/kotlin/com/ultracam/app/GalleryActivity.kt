package com.ultracam.app

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Один снимок или видео из папок UltraCam. */
class MediaItem(
    val uri: Uri,
    val isVideo: Boolean,
    val name: String,
    val dateSec: Long,
    val size: Long,
    val w: Int,
    val h: Int,
    val path: String
)

/** Читает снимки (Pictures/UltraCam) и видео (Movies/UltraCam), сделанные приложением. */
object GalleryStore {
    private fun query(ctx: Context, base: Uri, rel: String, video: Boolean, out: MutableList<MediaItem>) {
        val proj = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        try {
            ctx.contentResolver.query(
                base, proj,
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf("$rel%"),
                MediaStore.MediaColumns.DATE_ADDED + " DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        MediaItem(
                            ContentUris.withAppendedId(base, c.getLong(0)),
                            video,
                            c.getString(1) ?: "",
                            c.getLong(2),
                            c.getLong(3),
                            c.getInt(4),
                            c.getInt(5),
                            c.getString(6) ?: ""
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    fun load(ctx: Context): List<MediaItem> {
        val l = ArrayList<MediaItem>()
        query(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/UltraCam", false, l)
        query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/UltraCam", true, l)
        l.sortByDescending { it.dateSec }
        return l
    }

    fun latest(ctx: Context): Uri? = load(ctx).firstOrNull()?.uri
}

/** ImageView с щипком, перетаскиванием, двойным тапом и свайпом между снимками. */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    var onSwipeDown: (() -> Unit)? = null

    private val m = Matrix()
    private val vals = FloatArray(9)
    private var bmp: Bitmap? = null
    private var minScale = 1f

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isZoomed()) fit() else zoomBy(3f, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isZoomed()) return false
            m.postTranslate(-dx, -dy)
            clampMatrix()
            imageMatrix = m
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (isZoomed()) return false
            if (abs(vx) > 900f && abs(vx) > abs(vy) * 1.5f) {
                onSwipe?.invoke(if (vx < 0f) 1 else -1)
                return true
            }
            if (vy > 1600f && abs(vy) > abs(vx) * 2f) {
                onSwipeDown?.invoke()
                return true
            }
            return false
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun setBitmapFit(b: Bitmap?) {
        bmp = b
        setImageBitmap(b)
        scaleType = ScaleType.MATRIX
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fit()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
        m.reset()
        m.postScale(s, s)
        m.postTranslate((width - b.width * s) / 2f, (height - b.height * s) / 2f)
        minScale = s
        imageMatrix = m
    }

    private fun curScale(): Float {
        m.getValues(vals)
        return vals[Matrix.MSCALE_X]
    }

    private fun isZoomed(): Boolean = curScale() > minScale * 1.02f

    private fun zoomBy(f: Float, fx: Float, fy: Float) {
        val cur = curScale()
        if (cur <= 0f) return
        val target = (cur * f).coerceIn(minScale, minScale * 6f)
        val k = target / cur
        m.postScale(k, k, fx, fy)
        clampMatrix()
        imageMatrix = m
    }

    /** Не даём утащить картинку за край; если она меньше экрана — держим по центру. */
    private fun clampMatrix() {
        val b = bmp ?: return
        m.getValues(vals)
        val s = vals[Matrix.MSCALE_X]
        val tx = vals[Matrix.MTRANS_X]
        val ty = vals[Matrix.MTRANS_Y]
        val iw = b.width * s
        val ih = b.height * s
        val nx = if (iw <= width) (width - iw) / 2f else tx.coerceIn(width - iw, 0f)
        val ny = if (ih <= height) (height - ih) / 2f else ty.coerceIn(height - ih, 0f)
        m.postTranslate(nx - tx, ny - ty)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        if (!scaleDet.isInProgress) gestures.onTouchEvent(e)
        return true
    }
}

private class Cell(ctx: Context) : FrameLayout(ctx) {
    val img = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(0xFF1E1E1E.toInt())
    }
    val badge = TextView(ctx).apply {
        text = "▶"
        setTextColor(Color.WHITE)
        textSize = 14f
        setPadding(12, 4, 12, 4)
    }
    val chk = TextView(ctx).apply {
        text = "✓"
        setTextColor(Color.BLACK)
        textSize = 14f
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFFFC107.toInt())
        }
    }

    init {
        addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(
            badge,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)
        )
        val d = (24 * ctx.resources.displayMetrics.density).toInt()
        val mg = (6 * ctx.resources.displayMetrics.density).toInt()
        val lp = FrameLayout.LayoutParams(d, d, Gravity.TOP or Gravity.END)
        lp.setMargins(mg, mg, mg, mg)
        addView(chk, lp)
    }

    // квадратная ячейка
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

class GalleryActivity : AppCompatActivity() {

    private var items: List<MediaItem> = emptyList()
    private val selected = LinkedHashSet<Uri>()

    private lateinit var grid: GridView
    private lateinit var adapter: ThumbAdapter
    private lateinit var tvTitle: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnAll: TextView
    private lateinit var btnShare: TextView
    private lateinit var btnDelete: TextView
    private lateinit var tvEmpty: TextView

    private lateinit var viewer: FrameLayout
    private lateinit var zoom: ZoomImageView
    private lateinit var vTop: LinearLayout
    private lateinit var vBottom: LinearLayout
    private lateinit var vTitle: TextView
    private lateinit var vPlay: TextView
    private lateinit var vLive: TextView
    private lateinit var vVideo: VideoView
    private val liveMap = ConcurrentHashMap<Uri, Boolean>()
    private var viewIdx = -1
    private var viewGen = 0
    private var barsShown = true

    private val thumbPool = Executors.newFixedThreadPool(3)
    private val bigPool = Executors.newSingleThreadExecutor()
    private val cache = object : LruCache<Uri, Bitmap>(80) {}

    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) afterDelete()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun cols(): Int = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 5 else 3

    private fun label(text: String, sizeSp: Float, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // ---------- экран с сеткой ----------
        val screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF141414.toInt())
        }
        btnBack = label("←", 22f) { onBackAction() }
        tvTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
        }
        btnAll = label("Все", 15f) { selectAll() }
        btnShare = label("📤", 20f) { share(selected.toList()) }
        btnDelete = label("🗑", 20f) { askDelete(selected.toList()) }
        top.addView(btnBack, LinearLayout.LayoutParams(wrap, dp(52)))
        top.addView(tvTitle, LinearLayout.LayoutParams(0, wrap, 1f))
        top.addView(btnAll, LinearLayout.LayoutParams(wrap, dp(52)))
        top.addView(btnShare, LinearLayout.LayoutParams(wrap, dp(52)))
        top.addView(btnDelete, LinearLayout.LayoutParams(wrap, dp(52)))
        screen.addView(top, LinearLayout.LayoutParams(match, wrap))

        val body = FrameLayout(this)
        adapter = ThumbAdapter()
        grid = GridView(this).apply {
            numColumns = cols()
            horizontalSpacing = dp(2)
            verticalSpacing = dp(2)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            this.adapter = this@GalleryActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> onCellClick(pos) }
            setOnItemLongClickListener { _, _, pos, _ ->
                if (pos in items.indices) toggle(items[pos])
                true
            }
        }
        tvEmpty = TextView(this).apply {
            text = "Пока нет снимков"
            setTextColor(0xFF888888.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        body.addView(grid, FrameLayout.LayoutParams(match, match))
        body.addView(tvEmpty, FrameLayout.LayoutParams(match, match))
        screen.addView(body, LinearLayout.LayoutParams(match, 0, 1f))
        root.addView(screen, FrameLayout.LayoutParams(match, match))

        // ---------- полноэкранный просмотр ----------
        viewer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        zoom = ZoomImageView(this).apply {
            onSwipe = { dir -> showItem(viewIdx + dir) }
            onTap = { toggleBars() }
            onSwipeDown = { closeViewer() }
        }
        viewer.addView(zoom, FrameLayout.LayoutParams(match, match))

        vVideo = VideoView(this).apply {
            visibility = View.GONE
            setOnCompletionListener { stopLive() }
            setOnErrorListener { _, _, _ ->
                stopLive()
                true
            }
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_UP) stopLive()
                true
            }
        }
        viewer.addView(vVideo, FrameLayout.LayoutParams(match, match))

        vLive = TextView(this).apply {
            text = "◎ LIVE  ▶"
            textSize = 15f
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xFFFFC107.toInt())
            }
            visibility = View.GONE
            setOnClickListener { items.getOrNull(viewIdx)?.let { playLive(it) } }
        }
        viewer.addView(
            vLive,
            FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(72) }
        )

        vPlay = TextView(this).apply {
            text = "▶"
            textSize = 64f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener { items.getOrNull(viewIdx)?.let { playExternal(it) } }
        }
        viewer.addView(vPlay, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))

        vTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xAA000000.toInt())
        }
        vTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
        }
        vTop.addView(label("←", 22f) { closeViewer() }, LinearLayout.LayoutParams(wrap, dp(52)))
        vTop.addView(vTitle, LinearLayout.LayoutParams(0, wrap, 1f))
        viewer.addView(vTop, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        vBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xAA000000.toInt())
        }
        vBottom.addView(label("📤", 22f) { items.getOrNull(viewIdx)?.let { share(listOf(it.uri)) } }, LinearLayout.LayoutParams(0, dp(56), 1f))
        vBottom.addView(label("ℹ️", 22f) { items.getOrNull(viewIdx)?.let { showInfo(it) } }, LinearLayout.LayoutParams(0, dp(56), 1f))
        vBottom.addView(label("🗑", 22f) { items.getOrNull(viewIdx)?.let { askDelete(listOf(it.uri)) } }, LinearLayout.LayoutParams(0, dp(56), 1f))
        viewer.addView(vBottom, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        root.addView(viewer, FrameLayout.LayoutParams(match, match))
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = onBackAction()
        })
        refreshTop()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        grid.numColumns = cols()
    }

    override fun onDestroy() {
        thumbPool.shutdownNow()
        bigPool.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------
    // список
    // ---------------------------------------------------------------
    private fun reload() {
        Thread {
            val l = GalleryStore.load(this)
            runOnUiThread {
                items = l
                selected.retainAll(l.map { it.uri }.toSet())
                if (viewer.visibility == View.VISIBLE && viewIdx >= items.size) closeViewer()
                refreshTop()
            }
        }.start()
    }

    private fun refreshTop() {
        val sel = selected.isNotEmpty()
        tvTitle.text = if (sel) "Выбрано: ${selected.size}" else "Галерея · ${items.size}"
        btnBack.text = if (sel) "✕" else "←"
        val v = if (sel) View.VISIBLE else View.GONE
        btnAll.visibility = v
        btnShare.visibility = v
        btnDelete.visibility = v
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun toggle(m: MediaItem) {
        if (!selected.remove(m.uri)) selected.add(m.uri)
        refreshTop()
    }

    private fun selectAll() {
        for (m in items) selected.add(m.uri)
        refreshTop()
    }

    private fun onCellClick(pos: Int) {
        if (pos !in items.indices) return
        if (selected.isNotEmpty()) toggle(items[pos]) else openViewer(pos)
    }

    private fun onBackAction() {
        when {
            viewer.visibility == View.VISIBLE -> closeViewer()
            selected.isNotEmpty() -> {
                selected.clear()
                refreshTop()
            }
            else -> finish()
        }
    }

    private inner class ThumbAdapter : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? Cell) ?: Cell(this@GalleryActivity)
            val m = items[position]
            cell.tag = m.uri
            val isLive = liveMap[m.uri] == true
            cell.badge.text = if (isLive) "◎ LIVE" else "▶"
            cell.badge.visibility = if (m.isVideo || isLive) View.VISIBLE else View.GONE
            val sel = selected.contains(m.uri)
            cell.chk.visibility = if (sel) View.VISIBLE else View.GONE
            cell.img.alpha = if (sel) 0.55f else 1f
            if (!m.isVideo && !liveMap.containsKey(m.uri)) {
                thumbPool.execute {
                    val live = checkLive(m.uri)
                    if (live) runOnUiThread {
                        if (cell.tag == m.uri) {
                            cell.badge.text = "◎ LIVE"
                            cell.badge.visibility = View.VISIBLE
                        }
                    }
                }
            }
            val c = cache.get(m.uri)
            if (c != null) {
                cell.img.setImageBitmap(c)
            } else {
                cell.img.setImageDrawable(null)
                thumbPool.execute {
                    val b = try { contentResolver.loadThumbnail(m.uri, Size(256, 256), null) } catch (e: Throwable) { null }
                    if (b != null) {
                        cache.put(m.uri, b)
                        runOnUiThread { if (cell.tag == m.uri) cell.img.setImageBitmap(b) }
                    }
                }
            }
            return cell
        }
    }

    // ---------------------------------------------------------------
    // просмотр
    // ---------------------------------------------------------------
    private fun openViewer(idx: Int) {
        viewer.visibility = View.VISIBLE
        showBars(true)
        showItem(idx)
    }

    private fun closeViewer() {
        stopLive()
        vLive.visibility = View.GONE
        viewGen++
        viewer.visibility = View.GONE
        zoom.setBitmapFit(null)
        vPlay.visibility = View.GONE
    }

    private fun showBars(on: Boolean) {
        barsShown = on
        val v = if (on) View.VISIBLE else View.GONE
        vTop.visibility = v
        vBottom.visibility = v
    }

    private fun toggleBars() = showBars(!barsShown)

    private fun showItem(idx: Int) {
        if (idx < 0 || idx >= items.size) return
        viewIdx = idx
        val cur = items[idx]
        val gen = ++viewGen
        vTitle.text = "${idx + 1} / ${items.size}  ·  ${cur.name}"
        vPlay.visibility = if (cur.isVideo) View.VISIBLE else View.GONE
        stopLive()
        vLive.visibility = if (liveMap[cur.uri] == true) View.VISIBLE else View.GONE
        if (!cur.isVideo && !liveMap.containsKey(cur.uri)) {
            thumbPool.execute {
                val live = checkLive(cur.uri)
                if (live) runOnUiThread { if (gen == viewGen) vLive.visibility = View.VISIBLE }
            }
        }
        zoom.setBitmapFit(cache.get(cur.uri))   // сначала миниатюра, потом полное качество
        bigPool.execute {
            val b = try {
                if (cur.isVideo) contentResolver.loadThumbnail(cur.uri, Size(1080, 1080), null) else decodeBig(cur.uri)
            } catch (e: Throwable) {
                null
            }
            runOnUiThread { if (gen == viewGen && b != null) zoom.setBitmapFit(b) }
        }
    }

    private fun decodeBig(uri: Uri): Bitmap {
        val src = ImageDecoder.createSource(contentResolver, uri)
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val mx = max(info.size.width, info.size.height)
            if (mx > 3000) decoder.setTargetSampleSize((mx + 2999) / 3000)
        }
    }

    /** Есть ли в начале файла метки Motion Photo (читаем только первые 128 КБ). */
    private fun checkLive(uri: Uri): Boolean {
        liveMap[uri]?.let { return it }
        val live = try {
            contentResolver.openInputStream(uri)?.use { ins ->
                val buf = ByteArray(131072)
                var n = 0
                while (n < buf.size) {
                    val r = ins.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
                n > 0 && MotionPhoto.isMotion(buf, n)
            } ?: false
        } catch (e: Throwable) {
            false
        }
        liveMap[uri] = live
        return live
    }

    private fun playLive(m: MediaItem) {
        val gen = viewGen
        bigPool.execute {
            val mp4 = try {
                contentResolver.openInputStream(m.uri)?.use { it.readBytes() }?.let { MotionPhoto.extractVideo(it) }
            } catch (e: Throwable) {
                null
            }
            if (mp4 == null) {
                runOnUiThread { toast("В файле нет видео") }
                return@execute
            }
            val f = File(cacheDir, "live_play.mp4")
            try { f.writeBytes(mp4) } catch (e: Throwable) {
                runOnUiThread { toast("Не удалось подготовить видео") }
                return@execute
            }
            runOnUiThread {
                if (gen != viewGen) return@runOnUiThread
                vVideo.visibility = View.VISIBLE
                vVideo.setVideoPath(f.path)
                vVideo.setOnPreparedListener { it.isLooping = false; vVideo.start() }
            }
        }
    }

    private fun stopLive() {
        if (vVideo.visibility == View.VISIBLE) {
            try { vVideo.stopPlayback() } catch (_: Throwable) {}
            vVideo.visibility = View.GONE
        }
    }

    private fun playExternal(m: MediaItem) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(m.uri, "video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            toast("Нет видеоплеера")
        }
    }

    // ---------------------------------------------------------------
    // действия
    // ---------------------------------------------------------------
    private fun share(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val chosen = items.filter { uris.contains(it.uri) }
        val mime = when {
            chosen.isNotEmpty() && chosen.all { it.isVideo } -> "video/*"
            chosen.isNotEmpty() && chosen.none { it.isVideo } -> "image/*"
            else -> "*/*"
        }
        val i = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        i.type = mime
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(i, "Поделиться"))
        } catch (e: Exception) {
            toast("Не удалось поделиться")
        }
    }

    private fun showInfo(m: MediaItem) {
        val date = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(m.dateSec * 1000))
        val mb = "%.1f".format(Locale.US, m.size / 1048576.0)
        val sb = StringBuilder()
        sb.append("Имя: ").append(m.name).append('\n')
        sb.append("Дата: ").append(date).append('\n')
        sb.append("Размер: ").append(mb).append(" МБ\n")
        if (m.w > 0 && m.h > 0) sb.append("Разрешение: ").append(m.w).append("×").append(m.h).append('\n')
        sb.append("Папка: ").append(m.path)
        AlertDialog.Builder(this).setTitle("О файле").setMessage(sb.toString()).setPositiveButton("OK", null).show()
    }

    private fun askDelete(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) {
            deleteUris(uris)   // подтверждение покажет сама система
        } else {
            AlertDialog.Builder(this)
                .setMessage("Удалить файлов: ${uris.size}?")
                .setPositiveButton("Удалить") { _, _ -> deleteUris(uris) }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun deleteUris(uris: List<Uri>) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val pi = MediaStore.createDeleteRequest(contentResolver, uris)
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } catch (e: Exception) {
                toast("Не удалось удалить: ${e.message}")
            }
            return
        }
        for (u in uris) {
            try {
                contentResolver.delete(u, null, null)
            } catch (e: SecurityException) {
                val rse = e as? RecoverableSecurityException
                if (rse != null) {
                    deleteLauncher.launch(IntentSenderRequest.Builder(rse.userAction.actionIntent.intentSender).build())
                } else {
                    toast("Нет прав на удаление")
                }
                return
            } catch (e: Exception) {
                toast("Не удалось удалить: ${e.message}")
                return
            }
        }
        afterDelete()
    }

    private fun afterDelete() {
        selected.clear()
        if (viewer.visibility == View.VISIBLE) closeViewer()
        reload()
        toast("Удалено")
    }
}
