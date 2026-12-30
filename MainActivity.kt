package com.example.game

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.hypot
import kotlin.math.min

class MainActivity : Activity() {
    companion object {
        init { System.loadLibrary("game_core") }
    }

    external fun nativeReset(seed: Int)
    external fun nativeFrame(
        dt: Float, mx: Float, my: Float, lx: Float, ly: Float,
        fire: Boolean, dash: Boolean, aspect: Float,
        buffer: ByteBuffer, matrix: FloatArray, hud: FloatArray
    ): Int

    private lateinit var glView: GLSurfaceView
    private lateinit var hudView: HudView
    private val prefs by lazy { getSharedPreferences("records", Context.MODE_PRIVATE) }

    // ввод (UI-поток пишет, GL-поток читает)
    private val lock = Any()
    private var moveX = 0f
    private var moveY = 0f
    private var lookX = 0f
    private var lookY = 0f
    private var fireHeld = false
    private var fireTap = false
    private var dashTap = false

    @Volatile private var state = FloatArray(8).also { it[0] = 100f }
    @Volatile private var bestWave = 0
    @Volatile private var bestScore = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bestWave = prefs.getInt("wave", 0)
        bestScore = prefs.getInt("score", 0)
        restart()
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setRenderer(GameRenderer())
        }
        hudView = HudView(this)
        setContentView(FrameLayout(this).apply {
            addView(glView)
            addView(hudView)
        })
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
    }

    override fun onResume() { super.onResume(); glView.onResume() }
    override fun onPause() { glView.onPause(); saveRecord(); super.onPause() }

    private fun restart() = nativeReset(System.nanoTime().toInt())

    private fun saveRecord() {
        prefs.edit().putInt("wave", bestWave).putInt("score", bestScore).apply()
    }

    private inner class GameRenderer : GLSurfaceView.Renderer {
        private val buffer = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder())
        private val floats = buffer.asFloatBuffer()
        private val matrix = FloatArray(16)
        private var program = 0
        private var aPos = 0
        private var aColor = 0
        private var uMvp = 0
        private var aspect = 1.7f
        private var last = 0L
        private var wasDead = false

        private fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
                "uniform mat4 m;attribute vec3 p;attribute vec3 c;varying vec3 v;" +
                "void main(){v=c;gl_Position=m*vec4(p,1.0);}"))
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
                "precision mediump float;varying vec3 v;void main(){gl_FragColor=vec4(v,1.0);}"))
            GLES20.glLinkProgram(program)
            aPos = GLES20.glGetAttribLocation(program, "p")
            aColor = GLES20.glGetAttribLocation(program, "c")
            uMvp = GLES20.glGetUniformLocation(program, "m")
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
            GLES20.glClearColor(0.05f, 0.06f, 0.12f, 1f)
            last = 0L
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            aspect = width.toFloat() / height.coerceAtLeast(1)
        }

        override fun onDrawFrame(gl: GL10?) {
            val now = System.nanoTime()
            val dt = if (last == 0L) 0f else (now - last) / 1e9f
            last = now
            val next = FloatArray(8)
            val count = synchronized(lock) {
                val n = nativeFrame(dt, moveX, moveY, lookX, lookY, fireHeld || fireTap, dashTap,
                    aspect, buffer, matrix, next)
                lookX = 0f; lookY = 0f; fireTap = false; dashTap = false
                n
            }
            state = next

            val score = next[2].toInt()
            val wave = next[1].toInt()
            if (score > bestScore) bestScore = score
            if (wave > bestWave) bestWave = wave
            val dead = next[0] <= 0f
            if (dead && !wasDead) saveRecord()
            wasDead = dead

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, matrix, 0)
            floats.position(0)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 24, floats)
            GLES20.glEnableVertexAttribArray(aPos)
            floats.position(3)
            GLES20.glVertexAttribPointer(aColor, 3, GLES20.GL_FLOAT, false, 24, floats)
            GLES20.glEnableVertexAttribArray(aColor)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)
            hudView.postInvalidate()
        }
    }

    private inner class HudView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val d = resources.displayMetrics.density
        private var joyId = -1
        private var lookId = -1
        private var fireId = -1
        private var joyX = 0f
        private var joyY = 0f
        private var knobX = 0f
        private var knobY = 0f
        private var lastLookX = 0f
        private var lastLookY = 0f
        private var lastFireX = 0f
        private var lastFireY = 0f
        private var downTime = 0L
        private var travel = 0f

        private val fireX get() = width - 100 * d
        private val fireY get() = height - 100 * d
        private val dashX get() = width - 220 * d
        private val dashY get() = height - 60 * d

        private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float,
                         align: Paint.Align = Paint.Align.LEFT, color: Int = Color.WHITE) {
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.textSize = size * d
            paint.textAlign = align
            c.drawText(s, x, y, paint)
        }

        private fun circle(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
            paint.style = Paint.Style.FILL
            paint.color = color
            c.drawCircle(x, y, r, paint)
        }

        override fun onDraw(c: Canvas) {
            val s = state
            val cx = width / 2f
            val cy = height / 2f
            if (s[6] > 0f) c.drawColor(Color.argb((s[6] * 250).toInt().coerceIn(0, 120), 255, 0, 0))

            paint.color = if (s[5] > 0f) Color.YELLOW else Color.WHITE
            paint.strokeWidth = 2 * d
            c.drawLine(cx - 12 * d, cy, cx - 4 * d, cy, paint)
            c.drawLine(cx + 4 * d, cy, cx + 12 * d, cy, paint)
            c.drawLine(cx, cy - 12 * d, cx, cy - 4 * d, paint)
            c.drawLine(cx, cy + 4 * d, cx, cy + 12 * d, paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.DKGRAY
            c.drawRect(20 * d, 20 * d, 180 * d, 32 * d, paint)
            paint.color = if (s[0] > 35) Color.GREEN else Color.RED
            c.drawRect(20 * d, 20 * d, (20 + 1.6f * s[0]) * d, 32 * d, paint)
            text(c, "HP ${s[0].toInt()}", 20 * d, 52 * d, 16f)
            text(c, "Волна ${s[1].toInt()}", cx, 32 * d, 20f, Paint.Align.CENTER)
            text(c, "Счёт ${s[2].toInt()}", width - 20 * d, 32 * d, 18f, Paint.Align.RIGHT)
            text(c, "Рекорд: $bestScore / волна $bestWave", width - 20 * d, 54 * d, 13f,
                Paint.Align.RIGHT, Color.LTGRAY)
            if (s[3] > 1) text(c, "Комбо x${min(s[3].toInt(), 8)}", cx, 60 * d, 18f, Paint.Align.CENTER, Color.YELLOW)
            if (s[7] > 0) text(c, "Волна ${s[1].toInt() + 1} через ${s[7].toInt() + 1}", cx, cy - 50 * d,
                22f, Paint.Align.CENTER)

            if (joyId != -1) {
                circle(c, joyX, joyY, 60 * d, 0x33FFFFFF)
                circle(c, knobX, knobY, 26 * d, 0x88FFFFFF.toInt())
            }
            circle(c, fireX, fireY, 48 * d, 0x66FF4444)
            text(c, "ОГОНЬ", fireX, fireY + 5 * d, 15f, Paint.Align.CENTER)
            circle(c, dashX, dashY, 36 * d, if (s[4] >= 1f) 0x6644AAFF else 0x44888888)
            text(c, "РЫВОК", dashX, dashY + 5 * d, 13f, Paint.Align.CENTER)

            if (s[0] <= 0f) {
                c.drawColor(0xCC000000.toInt())
                text(c, "GAME OVER", cx, cy - 50 * d, 40f, Paint.Align.CENTER, Color.RED)
                text(c, "Волна ${s[1].toInt()}   Счёт ${s[2].toInt()}", cx, cy - 10 * d, 20f, Paint.Align.CENTER)
                paint.color = Color.rgb(60, 140, 230)
                c.drawRoundRect(cx - 90 * d, cy + 20 * d, cx + 90 * d, cy + 74 * d, 12 * d, 12 * d, paint)
                text(c, "РЕСТАРТ", cx, cy + 54 * d, 20f, Paint.Align.CENTER)
            }
        }

        private fun releaseAll() {
            joyId = -1; lookId = -1; fireId = -1
            synchronized(lock) { moveX = 0f; moveY = 0f; fireHeld = false }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val i = e.actionIndex
            val id = e.getPointerId(i)
            val x = e.getX(i)
            val y = e.getY(i)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (state[0] <= 0f) {
                        if (hypot((x - width / 2f) / 2f, y - height / 2f - 47 * d) < 45 * d) {
                            releaseAll()
                            restart()
                        }
                    } else if (hypot(x - fireX, y - fireY) < 60 * d) {
                        fireId = id; lastFireX = x; lastFireY = y
                        synchronized(lock) { fireHeld = true; fireTap = true }
                    } else if (hypot(x - dashX, y - dashY) < 46 * d) {
                        synchronized(lock) { dashTap = true }
                    } else if (x < width / 2f) {
                        if (joyId == -1) {
                            joyId = id; joyX = x; joyY = y; knobX = x; knobY = y
                        }
                    } else if (lookId == -1) {
                        lookId = id; lastLookX = x; lastLookY = y
                        downTime = e.eventTime; travel = 0f
                    }
                }
                MotionEvent.ACTION_MOVE -> for (p in 0 until e.pointerCount) {
                    val pid = e.getPointerId(p)
                    val px = e.getX(p)
                    val py = e.getY(p)
                    if (pid == joyId) {
                        val r = 60 * d
                        var dx = px - joyX
                        var dy = py - joyY
                        val len = hypot(dx, dy)
                        if (len > r) { dx *= r / len; dy *= r / len }
                        knobX = joyX + dx; knobY = joyY + dy
                        synchronized(lock) { moveX = dx / r; moveY = -dy / r }
                    } else if (pid == lookId) {
                        travel += hypot(px - lastLookX, py - lastLookY)
                        look(px - lastLookX, py - lastLookY)
                        lastLookX = px; lastLookY = py
                    } else if (pid == fireId) {
                        look(px - lastFireX, py - lastFireY)
                        lastFireX = px; lastFireY = py
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> when (id) {
                    joyId -> { joyId = -1; synchronized(lock) { moveX = 0f; moveY = 0f } }
                    fireId -> { fireId = -1; synchronized(lock) { fireHeld = false } }
                    lookId -> {
                        lookId = -1
                        if (e.eventTime - downTime < 200 && travel < 12 * d) synchronized(lock) { fireTap = true }
                    }
                }
                MotionEvent.ACTION_CANCEL -> releaseAll()
            }
            invalidate()
            return true
        }

        private fun look(dx: Float, dy: Float) = synchronized(lock) {
            lookX += dx / d * 0.006f
            lookY += dy / d * 0.005f
        }
    }
}
