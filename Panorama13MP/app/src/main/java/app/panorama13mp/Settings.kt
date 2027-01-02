package app.panorama13mp

import android.content.Context
import androidx.core.content.edit

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Ardışık karelerin örtüşme oranı. */
    var overlap: Float
        get() = prefs.getFloat("overlap", 0.35f)
        set(v) = prefs.edit { putFloat("overlap", v) }

    var heic: Boolean
        get() = prefs.getBoolean("heic", false)
        set(v) = prefs.edit { putBoolean("heic", v) }

    var autoCrop: Boolean
        get() = prefs.getBoolean("crop", true)
        set(v) = prefs.edit { putBoolean("crop", v) }

    /** 13 MP kaynak kareleri de galeriye kaydet. */
    var keepFrames: Boolean
        get() = prefs.getBoolean("frames", false)
        set(v) = prefs.edit { putBoolean("frames", v) }

    /** Tüm çekirdekler + GPU + geniş RAM. Kapalıyken GPU kullanılmaz ve RAM bütçesi düşer. */
    var turbo: Boolean
        get() = prefs.getBoolean("turbo", true)
        set(v) = prefs.edit { putBoolean("turbo", v) }
}
