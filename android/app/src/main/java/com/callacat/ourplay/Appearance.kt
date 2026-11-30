package com.callacat.ourplay

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * 外观三档：跟随系统 / 白天 / 夜间。
 * setDefaultNightMode 是进程级设置，进程被杀后由 [OurplayApp] 在启动时按持久化值重新应用；
 * 运行中切换会触发 Activity 重建（AppCompat 标准行为，无需重启 App）。
 */
object Appearance {
    const val PREFS = "ourplay"
    const val KEY_MODE = "theme_mode"
    const val MODE_SYSTEM = "system"
    const val MODE_DAY = "day"
    const val MODE_NIGHT = "night"

    fun mode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, MODE_SYSTEM)
            ?: MODE_SYSTEM

    fun setMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode).apply()
        AppCompatDelegate.setDefaultNightMode(nightModeOf(mode))
    }

    fun nightModeOf(mode: String): Int = when (mode) {
        MODE_DAY -> AppCompatDelegate.MODE_NIGHT_NO
        MODE_NIGHT -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    fun labelRes(mode: String): Int = when (mode) {
        MODE_DAY -> R.string.appearance_day
        MODE_NIGHT -> R.string.appearance_night
        else -> R.string.appearance_system
    }
}

class OurplayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(Appearance.nightModeOf(Appearance.mode(this)))
    }
}