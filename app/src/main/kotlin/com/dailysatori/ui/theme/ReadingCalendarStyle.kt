package com.dailysatori.ui.theme

import android.graphics.Bitmap
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dailysatori.R
import kotlin.random.Random

/** A light painted page in both themes. The reading sheet uses the active paper palette. */
object ReadingCalendarStyle {
    val ink = Color(0xFF263C44)
    val quoteInk = Color(0xFF193D46)
    val dateInk = Color(0xFF365760)
    val highlight = Color(0xFFD9B96F)
    val sharePaper = Color(0xFFF2E7D5)
    val sharePaperFiber = Color(0xFF7A5E3A)
    val ivory = Color(0xFFFFFCF2)
    val gold = Color(0xFFFFDF97)
    private val pine = Color(0xFF102F25)
    val bambooMist = Brush.verticalGradient(
        0.15f to Color.Transparent, 0.26f to AppColors.paperLightBackground.copy(alpha = 0.72f),
        0.43f to AppColors.paperLightBackground.copy(alpha = 0.72f), 0.60f to Color.Transparent,
    )
    val libraryMist = Brush.verticalGradient(
        0f to AppColors.paperLightBackground.copy(alpha = 0.62f),
        0.13f to AppColors.paperLightBackground.copy(alpha = 0.76f),
        0.40f to AppColors.paperLightBackground.copy(alpha = 0.76f),
        0.57f to Color.Transparent,
    )
    val shade = Brush.verticalGradient(
        0.68f to Color.Transparent, 0.80f to pine.copy(alpha = 0.18f),
        0.89f to pine.copy(alpha = 0.66f), 1f to pine.copy(alpha = 0.94f),
    )
    private val numerals = FontFamily(Font(R.font.newsreader_regular))
    val day = TextStyle(fontFamily = numerals, fontSize = 60.sp, lineHeight = 60.sp)
    val month = TextStyle(fontFamily = numerals, fontSize = 28.sp, lineHeight = 32.sp)
    val year = TextStyle(fontFamily = numerals, fontSize = 14.sp, letterSpacing = 3.sp)
    val quote = TextStyle(fontFamily = FontFamily(Font(R.font.ma_shan_zheng)), color = quoteInk,
        fontSize = 43.sp, lineHeight = 56.sp, lineBreak = LineBreak.Heading)
    val minQuote = 16.sp

    val paper = Color(0xFFF7F4EC)
    val nightPaper = Color(0xFF131311)
    val paperInk = Color(0xFF252320)
    val nightInk = Color(0xFFDFDBD2)
    val headingInk = Color(0xFF1E4B64)
    val nightHeadingInk = Color(0xFF8BC4E0)
    val dash = Color(0xFFB69254)
    val nightDash = Color(0xFFC8A76E)
    val dashWidth = 18.dp
    val heroHeight = 176.dp
    val smallHeroHeight = 168.dp
    val narrowPage = 370.dp
    val gutter = 22.dp
    val smallGutter = 19.dp
    val storyGap = 20.dp
    val sourceGap = 18.dp
    val progress = TextStyle(fontFamily = numerals, fontSize = 14.sp, letterSpacing = 0.4.sp)
    private val strictHeading = LineBreak.Heading.copy(strictness = LineBreak.Strictness.Strict)
    val paperQuote = quote.copy(fontSize = 29.sp, lineHeight = 40.sp, letterSpacing = 0.6.sp, lineBreak = strictHeading)
    val longQuote = paperQuote.copy(fontSize = 24.sp, lineHeight = 34.sp, letterSpacing = 0.25.sp)
    val creditSize = 12.5.sp
    val leadSize = 17.5.sp
    val proseHeight = 28.sp
    val storySize = 18.5.sp
    val noteSize = 11.5.sp
    val noteHeight = 17.sp

    // One small repeating tile, not a page-sized noise bitmap or a per-frame effect.
    val grain by lazy {
        val random = Random(0)
        val dots = IntArray(64 * 64) { (random.nextInt(6) shl 24) or if (random.nextBoolean()) 0xffffff else 0 }
        val tile = Bitmap.createBitmap(dots, 64, 64, Bitmap.Config.ARGB_8888).asImageBitmap()
        ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
    }

    fun wash(page: Color) = Brush.verticalGradient(
        0f to page.copy(alpha = 0.94f), 0.21f to page.copy(alpha = 0.70f),
        0.48f to Color.Transparent, 0.69f to Color.Transparent,
        0.82f to page.copy(alpha = 0.36f), 1f to page,
    )

    // Vertical object-position of the subject in the tall cover paintings.
    fun artworkPosition(id: String?) = when (id) {
        "009" -> 0.59f
        "011", "037" -> 0.64f
        "028", "029", "034", "036" -> 0.67f
        "003", "006", "022", "023", "033", "035", "040", "048" -> 0.70f
        "044" -> 0.77f
        "001", "014", "017", "020", "038", "047" -> 0.80f
        "016", "019", "031", "041" -> 0.85f
        "092", "107", "139", "146", "149", "162", "173", "186", "192", "206" -> 0.65f
        "065", "066", "075", "077", "079", "086", "089", "093", "095", "102",
        "106", "108", "109", "116", "117", "118", "121", "124", "125", "127",
        "128", "138", "145", "148", "150", "155", "156", "167", "172", "179",
        "180", "182", "183", "189", "190", "197", "198", "201", "202", "207",
        "211", "215" -> 0.70f
        "082", "090", "112", "154", "164", "176", "177", "185", "187" -> 0.72f
        "054", "055", "058", "068", "072", "084", "091", "100", "122", "134",
        "137", "143", "158", "168", "174", "191", "199", "200" -> 0.78f
        "060", "064", "071", "074", "078", "094", "099", "101", "110", "111",
        "113", "114", "120", "126", "129", "131", "133", "135", "159", "160",
        "165", "169", "193", "195", "210", "216" -> 0.81f
        "049", "052", "053", "056", "061", "062", "069", "073", "083", "096",
        "098", "136", "141", "142", "147", "151", "157", "166", "171", "175",
        "204", "209", "212" -> 0.84f
        "051", "057", "103", "214" -> 0.91f
        "218", "238", "253", "268", "290", "337", "339" -> 0.61f
        "227", "235", "239", "254", "255", "292", "295", "320", "329",
        "347", "357" -> 0.65f
        "219", "225", "246", "257", "297", "325", "336", "353" -> 0.68f
        "221", "224", "232", "240", "249", "288", "294", "296", "301",
        "303", "308", "313", "333", "341", "345", "356", "365" -> 0.71f
        "217", "228", "248", "250", "265", "273", "276", "283", "284",
        "302", "310", "317", "318", "350", "355", "363" -> 0.80f
        "229", "260", "287", "298", "312", "352" -> 0.84f
        else -> 0.75f
    }
}
