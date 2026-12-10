package com.example.venuswidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Після перезавантаження телефона або оновлення додатка відновлює стеження, якщо воно було увімкнене. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val restart = intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (restart && MonitorService.isEnabled(context)) {
            MonitorService.setEnabled(context, true)
        }
    }
}
