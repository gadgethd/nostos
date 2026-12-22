package dev.nostos.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.*
import org.commonmark.node.*
import org.commonmark.node.Text as MdText
import org.commonmark.parser.Parser

fun copyText(context: Context, text: String) {
    val clip = ClipData.newPlainText("Nostos", text)
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

private val parser by lazy {
    Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
}
private fun Node.children() = generateSequence(firstChild) { it.next }
internal typealias ReviewLink = (String) -> (() -> Unit)?
private fun AnnotatedString.Builder.inlines(node: Node, palette: ColorScheme, review: ReviewLink, depth: Int = 0) {
    if (depth > 48) return
    node.children().forEach { child ->
        fun descend() = inlines(child, palette, review, depth + 1)
        when (child) {
            is MdText -> append(child.literal)
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { descend() }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { descend() }
            is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { descend() }
            is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = palette.surfaceContainerHigh,
                color = palette.primary, fontSize = 14.sp)) { append(child.literal) }
            is HardLineBreak -> append('\n')
            is SoftLineBreak -> append('\n')
            is Link -> {
                val show = review(child.destination)
                if (show != null && child.firstChild != null) {
                    val link = LinkAnnotation.Clickable(child.destination, TextLinkStyles(SpanStyle(
                        color = palette.primary, textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Medium))) { show() }
                    withLink(link) { descend() }
                } else {
                    descend()
                    if ((child.firstChild as? MdText)?.literal != child.destination) append(" (${child.destination})")
                }
            }
            is Image -> { append("[Image · "); descend(); append("]") }
            is HtmlInline -> append(child.literal)
            else -> descend()
        }
    }
}
@Composable
internal fun Markdown(source: String, modifier: Modifier = Modifier, review: ReviewLink? = null) {
    if (source.isEmpty()) return
    // A cold parser involves class loading and table construction. Keep both off the
    // first frame, including for short saved replies. Plain text needs no parser.
    val formatted = remember(source) {
        source.startsWith("    ") || source.any { it in "\n\r\t*_~#>`[<&\\|+-" } ||
            source.first().isDigit() && (". " in source || ") " in source)
    }
    val document = if (!formatted) null else key(source) {
        produceState<Node?>(null) {
            value = withContext(Dispatchers.Default) { parser.parse(source) }
        }.value
    }
    SelectionContainer(modifier) {
        if (document == null) Text(source, style = fonts.bodyLarge)
        else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Blocks(document, review ?: { null })
        }
    }
}
@Composable
private fun Blocks(parent: Node, review: ReviewLink, depth: Int = 0) {
    val palette = colors
    if (depth > 10) {
        Text(buildAnnotatedString { inlines(parent, palette, review) })
        return
    }
    parent.children().forEach { block ->
        when (block) {
            is org.commonmark.node.Paragraph -> Text(buildAnnotatedString { inlines(block, palette, review) }, style = fonts.bodyLarge)
            is Heading -> Text(buildAnnotatedString { inlines(block, palette, review) }, style = when (block.level) {
                1 -> fonts.titleLarge
                2 -> fonts.titleMedium
                else -> fonts.titleSmall
            }, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            is FencedCodeBlock -> CodeBox(block.literal, block.info.substringBefore(" ").take(25))
            is IndentedCodeBlock -> CodeBox(block.literal, "")
            is HtmlBlock -> Text(block.literal)
            is ThematicBreak -> HorizontalDivider(color = palette.outlineVariant)
            is BlockQuote -> Column(Modifier.fillMaxWidth().background(palette.surfaceContainer, smallRound).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { Blocks(block, review, depth + 1) }
            is ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val start = (block as? OrderedList)?.markerStartNumber ?: 1
                block.children().forEachIndexed { i, item ->
                    // A list marker alone made TalkBack users swipe twice per line.
                    // Keep nested lists, code and their actions independently navigable.
                    val simple = item.firstChild is org.commonmark.node.Paragraph && item.firstChild == item.lastChild
                    Row(if (simple) Modifier.semantics(mergeDescendants = true) {} else Modifier,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if (block is OrderedList) "${i + start}." else "•", color = colors.primary,
                            fontWeight = FontWeight.Medium, style = fonts.bodyLarge)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { Blocks(item, review, depth + 1) }
                    }
                }
            }
            is TableBlock -> TableView(block, review)
            else -> Text(buildAnnotatedString { inlines(block, palette, review) })
        }
    }
}

@Composable
private fun CodeBox(code: String, language: String) {
    val context = LocalContext.current
    Surface(Modifier.fillMaxWidth(), shape = smallRound, color = Night, contentColor = Foam) {
        Column {
            Row(Modifier.fillMaxWidth().background(Color.White.copy(.065f)).padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(language.ifEmpty { "Code" }, style = fonts.labelLarge, color = Color(0xffc1d9eb), modifier = Modifier.weight(1f))
                Glyph(Icons.Rounded.ContentCopy, "Copy code", tint = Foam) { copyText(context, code) }
            }
            Text(code.trimEnd('\n'), fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 21.sp,
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(15.dp))
        }
    }
}

@Composable
private fun TableView(block: TableBlock, review: ReviewLink) {
    val palette = colors
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val count = (block.firstChild?.firstChild?.children()?.count() ?: 1).coerceAtLeast(1)
        val cellWidth = (maxWidth / count).coerceAtLeast(96.dp)
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            block.children().forEach { part ->
                part.children().forEach { row ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        row.children().forEach { cell ->
                            Text(buildAnnotatedString { inlines(cell, palette, review) },
                                Modifier.width(cellWidth).padding(end = 8.dp, top = 10.dp, bottom = 10.dp),
                                style = fonts.bodyMedium, fontWeight = if (part is TableHead) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                    HorizontalDivider(Modifier.width(cellWidth * count), color = palette.outlineVariant.copy(.66f))
                }
            }
        }
    }
}
