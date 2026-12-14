package com.appsonair.apppush.iam.render

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import android.view.View
import org.json.JSONObject

/**
 * What the page is told about where it is shown (§5.3 `init` and `insets`). Sizes in dp, which
 * equal CSS px in the WebView. The container (A7) fills in the real viewport and safe area; the
 * defaults from [from] are the whole screen with no insets.
 */
internal data class IamRenderEnvironment(
    val viewportWidthDp: Int,
    val viewportHeightDp: Int,
    val safeTopDp: Int = 0,
    val safeRightDp: Int = 0,
    val safeBottomDp: Int = 0,
    val safeLeftDp: Int = 0,
    /**
     * System font scale, always sent in `init`. Applied through `textZoom` unless the page opts
     * out with `<meta name="aoa-font-scale" content="page">` and scales by it itself (decision 5).
     */
    val fontScale: Float = 1f,
    /** The OS asks for reduced motion (animator duration scale 0). */
    val reduceMotion: Boolean = false,
    /** `light` or `dark`: the host app's current theme (Q16). */
    val theme: String = THEME_LIGHT,
    /** `ltr` or `rtl`. */
    val dir: String = "ltr"
) {
    fun viewportJson(): JSONObject = JSONObject().put("width", viewportWidthDp).put("height", viewportHeightDp)

    fun safeAreaJson(): JSONObject = JSONObject()
        .put("top", safeTopDp).put("right", safeRightDp).put("bottom", safeBottomDp).put("left", safeLeftDp)

    companion object {
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        /**
         * Reads the theme, font scale, motion and direction from [context]. Pass the host Activity
         * when there is one: its configuration reflects an app that forces light or dark.
         */
        fun from(context: Context): IamRenderEnvironment {
            val config = context.resources.configuration
            val animatorScale = runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f)
            return IamRenderEnvironment(
                viewportWidthDp = config.screenWidthDp,
                viewportHeightDp = config.screenHeightDp,
                fontScale = config.fontScale.takeIf { it > 0f } ?: 1f,
                reduceMotion = animatorScale == 0f,
                theme = themeOf(config),
                dir = if (config.layoutDirection == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"
            )
        }

        fun themeOf(config: Configuration): String =
            if (config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) THEME_DARK
            else THEME_LIGHT
    }
}
