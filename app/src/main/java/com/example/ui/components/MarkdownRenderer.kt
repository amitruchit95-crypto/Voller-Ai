package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.delay

private sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletItem(val marker: String, val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class MathBlock(val expression: String) : MarkdownBlock
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object DividerBlock : MarkdownBlock
}

private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.+)$")
private val BULLET_REGEX = Regex("^([-*•])\\s+(.+)$")
private val NUMBERED_REGEX = Regex("^(\\d+\\.)\\s+(.+)$")
private val LIST_START_REGEX = Regex("^([-*•]|\\d+\\.)\\s+")
private val INLINE_TOKEN_REGEX = Regex("(\\*\\*[^*]+\\*\\*|`[^`]+`|\\*[^*\\n]+\\*)")
private val LATEX_PAREN_REGEX = Regex("\\\\\\((.+?)\\\\\\)")
private val LATEX_DOLLAR_REGEX = Regex("\\$([^$\\n]+)\\$")
private val LATEX_FRAC_REGEX = Regex("\\\\frac\\{([^}]+)\\}\\{([^}]+)\\}")
private val LATEX_SQRT_REGEX = Regex("\\\\sqrt\\{([^}]+)\\}")

@Composable
fun MarkdownRenderer(
    markdown: String,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false
) {
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val onSurface = MaterialTheme.colorScheme.onSurface

    // Fast path during live streaming: single lightweight Text pass prevents layout shifts & frame drops
    if (isStreaming) {
        val streamingAnnotated = remember(markdown, codeBg, onSurface) {
            parseInlineMarkdown(markdown, codeBg, onSurface)
        }
        Text(
            text = streamingAnnotated,
            style = MaterialTheme.typography.bodyLarge,
            color = onSurface,
            modifier = modifier.fillMaxWidth()
        )
        return
    }

    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }

    SelectionContainer {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (block in blocks) {
                when (block) {
                    is MarkdownBlock.Heading -> {
                        val style = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                            2 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                            else -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                        }
                        val annotated = remember(block.text, codeBg, onSurface) {
                            parseInlineMarkdown(block.text, codeBg, onSurface)
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = annotated,
                            style = style,
                            color = onSurface
                        )
                    }
                    is MarkdownBlock.Paragraph -> {
                        val annotated = remember(block.text, codeBg, onSurface) {
                            parseInlineMarkdown(block.text, codeBg, onSurface)
                        }
                        Text(
                            text = annotated,
                            style = MaterialTheme.typography.bodyLarge,
                            color = onSurface
                        )
                    }
                    is MarkdownBlock.BulletItem -> {
                        val annotated = remember(block.text, codeBg, onSurface) {
                            parseInlineMarkdown(block.text, codeBg, onSurface)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = block.marker,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = annotated,
                                style = MaterialTheme.typography.bodyLarge,
                                color = onSurface,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    is MarkdownBlock.CodeBlock -> {
                        CodeBlockCard(language = block.language, code = block.code)
                    }
                    is MarkdownBlock.MathBlock -> {
                        MathEquationCard(expression = block.expression)
                    }
                    is MarkdownBlock.TableBlock -> {
                        MarkdownTableCard(headers = block.headers, rows = block.rows)
                    }
                    MarkdownBlock.DividerBlock -> {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockCard(language: String, code: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = language.ifBlank { "code" }.lowercase(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFontFamily
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        copied = true
                    }
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = "Copy code",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (copied) "Copied" else "Copy",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(14.dp)
            ) {
                Text(
                    text = code,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 13.sp,
                        lineHeight = 20.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun MathEquationCard(expression: String) {
    val formatted = remember(expression) { formatLatexMath(expression) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = formatted,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 14.5.sp,
                    lineHeight = 22.sp
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun MarkdownTableCard(headers: List<String>, rows: List<List<String>>) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .width(IntrinsicSize.Max)
        ) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(vertical = 8.dp, horizontal = 8.dp)
            ) {
                headers.forEach { header ->
                    Text(
                        text = formatLatexMath(header.trim()),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .widthIn(min = 104.dp, max = 220.dp)
                            .padding(horizontal = 8.dp)
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            rows.forEachIndexed { idx, row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp, horizontal = 8.dp)
                ) {
                    headers.indices.forEach { colIdx ->
                        val cell = row.getOrElse(colIdx) { "" }.trim()
                        Text(
                            text = formatLatexMath(cell),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .widthIn(min = 104.dp, max = 220.dp)
                                .padding(horizontal = 8.dp)
                        )
                    }
                }
                if (idx < rows.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(input: String): List<MarkdownBlock> {
    val lines = input.replace("\r\n", "\n").split("\n")
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val rawLine = lines[i]
        val trimmed = rawLine.trim()

        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // Fenced code block
        if (trimmed.startsWith("```")) {
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines.add(lines[i])
                i++
            }
            if (i < lines.size) i++ // consume closing ```
            blocks.add(MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            continue
        }

        // Display Math block $$...$$ or \[...\]
        if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) {
            val isBracket = trimmed.startsWith("\\[")
            val endToken = if (isBracket) "\\]" else "$$"
            val startToken = if (isBracket) "\\[" else "$$"
            val singleLine = trimmed.removePrefix(startToken)
            if (singleLine.contains(endToken) && singleLine.trim().endsWith(endToken)) {
                blocks.add(MarkdownBlock.MathBlock(singleLine.removeSuffix(endToken).trim()))
                i++
            } else {
                val mathLines = mutableListOf<String>()
                if (singleLine.isNotBlank()) mathLines.add(singleLine)
                i++
                while (i < lines.size && !lines[i].trim().endsWith(endToken)) {
                    mathLines.add(lines[i])
                    i++
                }
                if (i < lines.size) {
                    val last = lines[i].trim().removeSuffix(endToken).trim()
                    if (last.isNotBlank()) mathLines.add(last)
                    i++
                }
                blocks.add(MarkdownBlock.MathBlock(mathLines.joinToString("\n").trim()))
            }
            continue
        }

        // Horizontal rule
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            blocks.add(MarkdownBlock.DividerBlock)
            i++
            continue
        }

        // Markdown table
        if (trimmed.startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1].trim())) {
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].trim().startsWith("|")) {
                rows.add(splitTableRow(lines[i].trim()))
                i++
            }
            blocks.add(MarkdownBlock.TableBlock(headers, rows))
            continue
        }

        // Headings
        val headingMatch = HEADING_REGEX.find(trimmed)
        if (headingMatch != null) {
            val level = headingMatch.groupValues[1].length
            blocks.add(MarkdownBlock.Heading(level, headingMatch.groupValues[2]))
            i++
            continue
        }

        // Bullet or numbered list item
        val bulletMatch = BULLET_REGEX.find(trimmed)
        if (bulletMatch != null) {
            blocks.add(MarkdownBlock.BulletItem("•", bulletMatch.groupValues[2]))
            i++
            continue
        }
        val numMatch = NUMBERED_REGEX.find(trimmed)
        if (numMatch != null) {
            blocks.add(MarkdownBlock.BulletItem(numMatch.groupValues[1], numMatch.groupValues[2]))
            i++
            continue
        }

        // Regular paragraph (merge consecutive normal lines)
        val paraLines = mutableListOf(rawLine)
        i++
        while (i < lines.size) {
            val next = lines[i].trim()
            if (next.isEmpty() || next.startsWith("```") || next.startsWith("#") ||
                next.startsWith("$$") || next.startsWith("\\[") || next.startsWith("|") ||
                LIST_START_REGEX.containsMatchIn(next) ||
                next == "---" || next == "***"
            ) {
                break
            }
            paraLines.add(lines[i])
            i++
        }
        blocks.add(MarkdownBlock.Paragraph(paraLines.joinToString("\n")))
    }

    return blocks
}

private fun isTableSeparator(line: String): Boolean {
    if (!line.startsWith("|")) return false
    val cleaned = line.replace("|", "").replace("-", "").replace(":", "").replace(" ", "")
    return cleaned.isEmpty() && line.contains("-")
}

private fun splitTableRow(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split("|")

private fun parseInlineMarkdown(
    text: String,
    codeBg: androidx.compose.ui.graphics.Color,
    onSurface: androidx.compose.ui.graphics.Color
): AnnotatedString = buildAnnotatedString {
    val prepared = formatInlineLatex(text)
    var lastIndex = 0
    for (match in INLINE_TOKEN_REGEX.findAll(prepared)) {
        if (match.range.first > lastIndex) {
            append(prepared.substring(lastIndex, match.range.first))
        }
        val token = match.value
        when {
            token.startsWith("**") && token.endsWith("**") -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = onSurface)) {
                    append(token.substring(2, token.length - 2))
                }
            }
            token.startsWith("`") && token.endsWith("`") -> {
                withStyle(
                    SpanStyle(
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 13.5.sp,
                        background = codeBg
                    )
                ) {
                    append(" ${token.substring(1, token.length - 1)} ")
                }
            }
            token.startsWith("*") && token.endsWith("*") -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(token.substring(1, token.length - 1))
                }
            }
            else -> append(token)
        }
        lastIndex = match.range.last + 1
    }
    if (lastIndex < prepared.length) {
        append(prepared.substring(lastIndex))
    }
}

private fun formatInlineLatex(input: String): String {
    var result = LATEX_PAREN_REGEX.replace(input) { match ->
        formatLatexMath(match.groupValues[1])
    }
    result = LATEX_DOLLAR_REGEX.replace(result) { match ->
        formatLatexMath(match.groupValues[1])
    }
    return result
}

private fun formatLatexMath(expr: String): String {
    return LATEX_SQRT_REGEX.replace(
        LATEX_FRAC_REGEX.replace(expr, "($1)/($2)"),
        "√($1)"
    )
        .replace("\\times", "×")
        .replace("\\cdot", "·")
        .replace("\\div", "÷")
        .replace("\\pm", "±")
        .replace("\\leq", "≤")
        .replace("\\le", "≤")
        .replace("\\geq", "≥")
        .replace("\\ge", "≥")
        .replace("\\neq", "≠")
        .replace("\\approx", "≈")
        .replace("\\infty", "∞")
        .replace("\\sum", "∑")
        .replace("\\int", "∫")
        .replace("\\prod", "∏")
        .replace("\\partial", "∂")
        .replace("\\nabla", "∇")
        .replace("\\rightarrow", "→")
        .replace("\\to", "→")
        .replace("\\Rightarrow", "⇒")
        .replace("\\alpha", "α")
        .replace("\\beta", "β")
        .replace("\\gamma", "γ")
        .replace("\\delta", "δ")
        .replace("\\Delta", "Δ")
        .replace("\\theta", "θ")
        .replace("\\lambda", "λ")
        .replace("\\mu", "μ")
        .replace("\\pi", "π")
        .replace("\\sigma", "σ")
        .replace("\\omega", "ω")
        .replace("\\Omega", "Ω")
        .replace("^2", "²")
        .replace("^3", "³")
        .replace("^{2}", "²")
        .replace("^{3}", "³")
        .replace("\\left", "")
        .replace("\\right", "")
        .replace("\\,", " ")
        .replace("\\;", " ")
        .trim()
}
