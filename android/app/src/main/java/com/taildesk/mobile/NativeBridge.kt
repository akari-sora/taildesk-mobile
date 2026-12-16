package com.taildesk.mobile

import android.view.Surface

object NativeBridge {
    init {
        System.loadLibrary("tr_ffi")
    }

    external fun probeInterfacesJson(): String
    external fun prepareSession(requireTs: Boolean, explicitBind: Boolean, hintIp: String, hevcLevel: Int): String
    external fun attachSurface(handle: Long, surface: Surface?)
    external fun startAndroidSession(handle: Long, answerSdp: String): Int
    external fun pointerMove(handle: Long, x: Float, y: Float)
    external fun mouseButton(handle: Long, down: Boolean, btn: Int, x: Float, y: Float)
    external fun wheel(handle: Long, dx: Float, dy: Float)
    external fun sendKey(handle: Long, down: Boolean, repeat: Boolean, code: String)
    external fun sendText(handle: Long, text: String)
    external fun sendSas(handle: Long)
    external fun destroySession(handle: Long)
}
