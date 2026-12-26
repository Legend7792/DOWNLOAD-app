package cu.nodo.dm

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.widget.TextView

data class Pal(
    val name: String, val bg: Int, val surface: Int, val line: Int,
    val text: Int, val muted: Int, val accent: Int, val ok: Int, val warn: Int, val err: Int
)

object Theme {
    val ALL = listOf(
        Pal("Nodo",   0xFF0B0F14.toInt(), 0xFF121821.toInt(), 0xFF243040.toInt(), 0xFFE6EDF3.toInt(), 0xFF8B98A8.toInt(), 0xFF3B82F6.toInt(), 0xFF22C55E.toInt(), 0xFFF59E0B.toInt(), 0xFFEF4444.toInt()),
        Pal("Cobre",  0xFF140A04.toInt(), 0xFF211208.toInt(), 0xFF3E2412.toInt(), 0xFFF7ECD8.toInt(), 0xFFB39A80.toInt(), 0xFFFF9D2E.toInt(), 0xFF7FCC12.toInt(), 0xFFFFD23D.toInt(), 0xFFFF3D6E.toInt()),
        Pal("Hielo",  0xFF050D16.toInt(), 0xFF0C1F31.toInt(), 0xFF1A3D59.toInt(), 0xFFE6F2F7.toInt(), 0xFF8FA9B8.toInt(), 0xFF3DDCFF.toInt(), 0xFF5BFFB0.toInt(), 0xFFFFC93D.toInt(), 0xFFFF3D7F.toInt()),
        Pal("Savana", 0xFF0D1206.toInt(), 0xFF1C2810.toInt(), 0xFF38501F.toInt(), 0xFFF2F5E0.toInt(), 0xFFA3B389.toInt(), 0xFFA8FF2E.toInt(), 0xFF2EFFC8.toInt(), 0xFFFFB52E.toInt(), 0xFFFF2E5F.toInt()),
        Pal("Claro",  0xFFF3F5F7.toInt(), 0xFFFFFFFF.toInt(), 0xFFD6DCE3.toInt(), 0xFF10151B.toInt(), 0xFF5C6874.toInt(), 0xFF1D6FE0.toInt(), 0xFF15803D.toInt(), 0xFFB45309.toInt(), 0xFFB91C1C.toInt())
    )

    fun cur(): Pal = ALL[Prefs.theme.coerceIn(0, ALL.size - 1)]

    private fun dp(v: View, n: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, n, v.resources.displayMetrics)

    fun card(v: View, p: Pal = cur(), radius: Float = 14f): Drawable =
        GradientDrawable().apply {
            cornerRadius = dp(v, radius)
            setColor(p.surface)
            setStroke(dp(v, 1f).toInt(), p.line)
        }

    fun input(v: View, p: Pal = cur()): Drawable =
        GradientDrawable().apply {
            cornerRadius = dp(v, 10f)
            setColor(if (p.bg == 0xFFF3F5F7.toInt()) 0xFFF7F9FB.toInt() else 0xFF0A0E13.toInt())
            setStroke(dp(v, 1f).toInt(), p.line)
        }

    fun bar(v: View, color: Int, radius: Float = 6f): Drawable =
        GradientDrawable().apply { cornerRadius = dp(v, radius); setColor(color) }

    fun tint(b: com.google.android.material.button.MaterialButton, color: Int) {
        b.setTextColor(color)
        b.rippleColor = ColorStateList.valueOf(color)
    }

    fun text(t: TextView, color: Int) = t.setTextColor(color)
}
