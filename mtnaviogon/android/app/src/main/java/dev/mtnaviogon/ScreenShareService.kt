package dev.mtnaviogon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import java.io.ByteArrayOutputStream

/** Захват экрана, вырезание области, JPEG 360x360, отправка на плату. */
class ScreenShareService : Service() {

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var lastSent = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("share", "Трансляция", NotificationManager.IMPORTANCE_LOW))
        // Сначала foreground, потом getMediaProjection: так требует Android 14.
        startForeground(1, Notification.Builder(this, "share").setContentTitle("MTNaviogon: трансляция на плату")
            .setSmallIcon(android.R.drawable.ic_menu_view).build())
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        thread = HandlerThread("capture").also { it.start() }
        val handler = Handler(thread!!.looper)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = projection!!.createVirtualDisplay("mtnaviogon", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler)
        Link.start()
        reader!!.setOnImageAvailableListener({ r -> onFrame(r, w, h) }, handler)
        return START_NOT_STICKY
    }

    private fun onFrame(r: ImageReader, w: Int, h: Int) {
        val img = r.acquireLatestImage() ?: return
        try {
            val now = System.currentTimeMillis()
            if (now - lastSent < Settings.minFrameGapMs) return
            lastSent = now
            val plane = img.planes[0]
            val rowPad = plane.rowStride - plane.pixelStride * w
            val full = Bitmap.createBitmap(w + rowPad / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(plane.buffer)
            // Область в долях экрана (0..1), задаётся в настройках.
            val rx = (Settings.cropX * w).toInt().coerceIn(0, w - 2)
            val ry = (Settings.cropY * h).toInt().coerceIn(0, h - 2)
            val rw = (Settings.cropW * w).toInt().coerceIn(2, w - rx)
            val rh = (Settings.cropH * h).toInt().coerceIn(2, h - ry)
            val part = Bitmap.createBitmap(full, rx, ry, rw, rh)
            val out = Bitmap.createScaledBitmap(part, 360, 360, true)
            val bos = ByteArrayOutputStream(24_000)
            out.compress(Bitmap.CompressFormat.JPEG, Settings.jpegQuality, bos)
            Link.sendFrame(bos.toByteArray())
            full.recycle(); if (part !== full) part.recycle(); out.recycle()
        } finally {
            img.close()
        }
    }

    override fun onDestroy() {
        Link.sendStop()
        display?.release(); reader?.close(); projection?.stop(); thread?.quitSafely()
        super.onDestroy()
    }
}
