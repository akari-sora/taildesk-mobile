package com.taildesk.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import kotlin.math.hypot

class RemoteSessionView(context: Context) : FrameLayout(context) {
    val surfaceView = SurfaceView(context)
    private var sessionHandle: Long = 0L

    private var cursorX = 0.5f
    private var cursorY = 0.5f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTimeMs = 0L
    private var isDraggingLeft = false
    private var movedBeyondTap = false

    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
    }

    init {
        setWillNotDraw(false)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (sessionHandle != 0L) NativeBridge.attachSurface(sessionHandle, holder.surface)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // Fold7 內外螢幕展開或旋轉時，動態呼叫 AMediaCodec_setOutputSurface 不中斷連線
                if (sessionHandle != 0L) NativeBridge.attachSurface(sessionHandle, holder.surface)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (sessionHandle != 0L) NativeBridge.attachSurface(sessionHandle, null)
            }
        })
    }

    fun bindSession(handle: Long) {
        sessionHandle = handle
        if (surfaceView.holder.surface.isValid) {
            NativeBridge.attachSurface(handle, surfaceView.holder.surface)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // 本地零延遲游標繪製 (搭配 showCursor = false)
        val px = cursorX * width
        val py = cursorY * height
        canvas.drawCircle(px, py, 10f, cursorPaint)
    }

    private fun applyTrackpadDelta(dxPx: Float, dyPx: Float) {
        if (width <= 0 || height <= 0) return
        val step = hypot(dxPx, dyPx)
        val gain = (1.0f + (step / 18.0f).coerceIn(0f, 1.8f))
        cursorX = (cursorX + (dxPx * gain) / width).coerceIn(0f, 1f)
        cursorY = (cursorY + (dyPx * gain) / height).coerceIn(0f, 1f)
        if (sessionHandle != 0L) {
            NativeBridge.pointerMove(sessionHandle, cursorX, cursorY)
        }
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (sessionHandle == 0L) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                downTimeMs = event.eventTime
                movedBeyondTap = false
                isDraggingLeft = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2 && !movedBeyondTap) {
                    // 雙指輕點 = 右鍵點擊
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    NativeBridge.mouseButton(sessionHandle, true, 2, cursorX, cursorY)
                    NativeBridge.mouseButton(sessionHandle, false, 2, cursorX, cursorY)
                    movedBeyondTap = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1) {
                    // 讀取完整 120Hz 歷史批次採樣點，消除快速滑動折線感
                    for (h in 0 until event.historySize) {
                        val hx = event.getHistoricalX(0, h)
                        val hy = event.getHistoricalY(0, h)
                        val dx = hx - lastTouchX
                        val dy = hy - lastTouchY
                        if (hypot(dx, dy) > 2.5f) movedBeyondTap = true
                        applyTrackpadDelta(dx, dy)
                        lastTouchX = hx
                        lastTouchY = hy
                    }
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    if (!movedBeyondTap && (event.eventTime - downTimeMs) > 420L) {
                        // 長按進入左鍵拖曳（自動切入 Reliable 'input' 通道）
                        isDraggingLeft = true
                        movedBeyondTap = true
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        NativeBridge.mouseButton(sessionHandle, true, 0, cursorX, cursorY)
                    }
                    if (hypot(dx, dy) > 2.5f) movedBeyondTap = true
                    applyTrackpadDelta(dx, dy)
                    lastTouchX = event.x
                    lastTouchY = event.y
                } else if (event.pointerCount == 2) {
                    // 雙指平行捲動：位移取負號符合觸控直覺，pixel_units = true
                    val dy = -(event.getY(0) - lastTouchY)
                    val dx = -(event.getX(0) - lastTouchX)
                    NativeBridge.wheel(sessionHandle, dx, dy)
                    lastTouchX = event.getX(0)
                    lastTouchY = event.getY(0)
                    movedBeyondTap = true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingLeft) {
                    NativeBridge.mouseButton(sessionHandle, false, 0, cursorX, cursorY)
                    isDraggingLeft = false
                } else if (!movedBeyondTap && event.actionMasked == MotionEvent.ACTION_UP) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    NativeBridge.mouseButton(sessionHandle, true, 0, cursorX, cursorY)
                    NativeBridge.mouseButton(sessionHandle, false, 0, cursorX, cursorY)
                }
            }
        }
        return true
    }
}
