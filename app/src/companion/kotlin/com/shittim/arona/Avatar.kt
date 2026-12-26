package com.shittim.arona

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.graphics.*
import android.media.MediaPlayer
import android.os.*
import android.service.wallpaper.WallpaperService
import android.view.*
import android.widget.RemoteViews
import android.util.LruCache
import kotlin.math.*

class Portrait(val context: Context) {
    private val cache = LruCache<Int, Bitmap>(39)
    private var player: MediaPlayer? = null
    var reaction = 0L
    var speaking = false
    var mood = ""
    var scale = 1f
    private val poses by lazy { context.assets.list("poses").orEmpty().toSet() }
    private val placeholder by lazy {
        Bitmap.createBitmap(480, 880, Bitmap.Config.ARGB_8888).also { bitmap ->
            requireNotNull(context.getDrawable(R.drawable.arona)).apply {
                setBounds(24, 8, 456, 440)
                draw(Canvas(bitmap))
            }
        }
    }
    private fun frame(id: Int) = if ("$id.webp" !in poses) placeholder else cache.get(id) ?: context.assets.open("poses/$id.webp").use {
        BitmapFactory.decodeStream(it).also { bitmap -> cache.put(id,bitmap) }
    }
    fun draw(canvas: Canvas, wallpaper: Boolean = false) {
        val time = SystemClock.uptimeMillis()
        val id = when {
            time < reaction -> 43
            speaking || player?.isPlaying == true -> if(time/150%2==0L) 40 else 32
            time%5400<160 -> 65
            mood=="Только Арона" && time%4000<2100 -> 58
            mood=="Юи" && time%4000<1500 -> 41
            mood=="Лэйн" && time%4000<1800 -> 47
            else -> (time/105%32).toInt()
        }
        val bitmap = frame(id)
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val height = if (wallpaper) min(w*1.6f,h*.8f) else h*1.94f*scale
        val width = height*bitmap.width/bitmap.height
        val offset = if (wallpaper) h-height else 0f
        val bg = if (mood=="Только Арона") 0xff61354a.toInt() else 0xff1d5276.toInt()
        val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        brush.shader = LinearGradient(0f,0f,w,h,bg,0xff101b33.toInt(),Shader.TileMode.CLAMP)
        canvas.drawRoundRect(0f,0f,w,h,if(wallpaper) 0f else 42f,if(wallpaper) 0f else 42f,brush)
        brush.shader=null
        brush.color=0x22b4f8ff
        for(i in 0..15) canvas.drawCircle(w*(i*17%19)/19,h*((i*83+time/95)%500)/500,4f+i%5,brush)
        brush.alpha=255
        canvas.drawBitmap(bitmap,null,RectF((w-width)/2,offset,(w+width)/2,offset+height),brush)
    }
    fun touch(head: Boolean) {
        reaction=SystemClock.uptimeMillis()+1800
        if(Profile(context).flag("quiet")) return
        val dir=if(head) "voice" else "fx"
        val file=context.assets.list(dir)?.randomOrNull() ?: return
        release()
        runCatching {
            player = MediaPlayer().apply {
                context.assets.openFd("$dir/$file").use { setDataSource(it.fileDescriptor,it.startOffset,it.length) }
                setOnCompletionListener { releasePlayer -> releasePlayer.release(); player=null }
                prepare()
                start()
            }
        }
    }
    fun release() {
        player?.release()
        player=null
    }
}

class Avatar(context: Context) : View(context) {
    val portrait=Portrait(context)
    private val detector=ScaleGestureDetector(context,object: ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            portrait.scale=(portrait.scale*detector.scaleFactor).coerceIn(.6f,1.35f)
            return true
        }
    })
    override fun onDraw(canvas: Canvas) {
        portrait.draw(canvas)
        postInvalidateDelayed(100)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        detector.onTouchEvent(event)
        if(event.action==MotionEvent.ACTION_UP && event.eventTime-event.downTime<450) {
            portrait.touch(event.y<height*.72)
            Profile(context).reward(1)
            performClick()
        }
        return true
    }
    override fun onDetachedFromWindow() {
        portrait.release()
        super.onDetachedFromWindow()
    }
}

class AronaWallpaper : WallpaperService() {
    override fun onCreateEngine() = object: Engine() {
        val portrait = Portrait(this@AronaWallpaper)
        val timer = Handler(Looper.getMainLooper())
        val draw = object: Runnable {
            override fun run() {
                if(!isVisible || !surfaceHolder.surface.isValid) return
                val canvas=surfaceHolder.lockCanvas() ?: return
                try { portrait.draw(canvas,true) } finally { surfaceHolder.unlockCanvasAndPost(canvas) }
                timer.postDelayed(this,110)
            }
        }
        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(true)
        }
        override fun onVisibilityChanged(visible: Boolean) {
            timer.removeCallbacks(draw)
            if(visible) timer.post(draw) else portrait.release()
        }
        override fun onTouchEvent(event: MotionEvent) {
            if(event.action==MotionEvent.ACTION_UP) portrait.touch(event.y<surfaceHolder.surfaceFrame.height()*.5)
        }
        override fun onDestroy() {
            timer.removeCallbacks(draw)
            portrait.release()
            super.onDestroy()
        }
    }
}

class AronaWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views=RemoteViews(context.packageName,R.layout.widget)
        views.setOnClickPendingIntent(R.id.open,PendingIntent.getActivity(context,9,
            Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
        manager.updateAppWidget(ids,views)
    }
}
