package com.teilen.app.core

import android.content.Context
import java.lang.ref.WeakReference

/**
 * Global application context holder so background services, network clients,
 * and discovery monitors can query application resources safely.
 */
object AppContextHolder {
    private var contextRef: WeakReference<Context>? = null

    fun set(context: Context) {
        contextRef = WeakReference(context.applicationContext)
    }

    fun get(): Context? = contextRef?.get()
}
