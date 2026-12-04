package io.nekohasekai.sagernet.update

import android.graphics.Typeface
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.ClickableSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.widget.TextView
import io.nekohasekai.sagernet.ktx.launchCustomTab

/**
 * CHANGELOG.md (the desktop's format: `#### <version>` sections, newest first) as update release notes. CI publishes a
 * version's section as its release body (buildScript/release_notes.sh); the updater reads the file at the offered tag.
 */
object ReleaseNotes {

    private const val HEADING = "#### "

    /** Sections after [installed] up to [target]; a stable release's own section covers its pre-releases. */
    fun select(changelog: String, installed: String, target: String): String {
        val current = Semver.parse(installed) ?: return ""
        val offered = Semver.parse(target) ?: return ""
        val withPreReleases = offered.pre.isNotEmpty()

        val sections = ArrayList<String>()
        var heading: String? = null
        val body = ArrayList<String>()
        fun flush() {
            val version = heading?.let(Semver::parse) ?: return
            val text = body.joinToString("\n").trim()
            if (text.isEmpty() || Semver.compare(version, current) <= 0 || Semver.compare(version, offered) > 0) return
            if (version.pre.isNotEmpty() && !withPreReleases) return
            sections += "$HEADING$heading\n\n$text"
        }
        for (line in changelog.lineSequence().map { it.removeSuffix("\r") }) {
            if (line.startsWith(HEADING)) {
                flush()
                heading = line.substring(HEADING.length).trim()
                body.clear()
            } else {
                body += line
            }
        }
        flush()
        return sections.joinToString("\n\n")
    }

    private val atxHeading = Regex("""^#{1,6}\s+""")
    private val inline = Regex("""\*\*(.+?)\*\*|`([^`]+)`|\[([^\]]+)]\((https?://[^)\s]+)\)""")

    enum class Kind { HEADING, BULLET, TEXT }

    /** One line of the notes; [gapBefore]: an empty line separates it from the previous one. */
    class Block(val kind: Kind, val text: String, val gapBefore: Boolean)

    /** A run of a line's text: bold (also inside other runs), code or a link to [url]. */
    class Run(val text: String, val bold: Boolean = false, val code: Boolean = false, val url: String? = null)

    /** The lines of the subset CHANGELOG.md uses: headings, `*`/`-` bullets and paragraphs. */
    fun blocks(markdown: String): List<Block> {
        val blocks = ArrayList<Block>()
        var gap = false
        for (raw in markdown.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) {
                gap = blocks.isNotEmpty()
                continue
            }
            val heading = atxHeading.find(line)
            blocks += when {
                heading != null -> Block(Kind.HEADING, line.substring(heading.range.last + 1).trim(), gap)
                line.startsWith("* ") || line.startsWith("- ") -> Block(Kind.BULLET, line.substring(2).trim(), gap)
                else -> Block(Kind.TEXT, line, gap)
            }
            gap = false
        }
        return blocks
    }

    /** The runs of a line: bold, code and http(s) links. */
    fun runs(text: String, bold: Boolean = false): List<Run> {
        val runs = ArrayList<Run>()
        var last = 0
        for (match in inline.findAll(text)) {
            if (match.range.first > last) runs += Run(text.substring(last, match.range.first), bold)
            last = match.range.last + 1
            val (strong, code, label, url) = match.destructured
            runs += when {
                strong.isNotEmpty() -> runs(strong, bold = true)
                code.isNotEmpty() -> listOf(Run(code, bold, code = true))
                else -> listOf(Run(label, bold, url = url))
            }
        }
        if (last < text.length) runs += Run(text.substring(last), bold)
        return runs
    }

    /**
     * The notes styled for [view]. Links are plain [ClickableSpan]s because the view's autoLink would drop URLSpans.
     */
    fun render(markdown: String, view: TextView): CharSequence {
        val density = view.resources.displayMetrics.density
        val out = SpannableStringBuilder()
        for (block in blocks(markdown)) {
            if (out.isNotEmpty()) out.append(if (block.gapBefore) "\n\n" else "\n")
            val start = out.length
            appendRuns(out, block.text)
            when (block.kind) {
                Kind.HEADING -> {
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.15f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                Kind.BULLET -> {
                    val bulletGap = (8 * density).toInt()
                    val bullet = if (Build.VERSION.SDK_INT >= 28) {
                        BulletSpan(bulletGap, view.currentTextColor, (2 * density).toInt())
                    } else {
                        BulletSpan(bulletGap)
                    }
                    out.setSpan(bullet, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                Kind.TEXT -> Unit
            }
        }
        return out
    }

    private fun appendRuns(out: SpannableStringBuilder, text: String) {
        for (run in runs(text)) {
            val start = out.length
            out.append(run.text)
            if (run.bold) out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (run.code) out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            run.url?.let { out.setSpan(LinkSpan(it), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
    }

    private class LinkSpan(private val url: String) : ClickableSpan() {
        override fun onClick(widget: View) {
            widget.context.launchCustomTab(url)
        }
    }
}
