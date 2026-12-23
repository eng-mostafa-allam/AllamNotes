package com.xnotes.platform

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM-testable parser & serializer for AI Mind Map trees (Idea 6).
 *
 * Primary input format is an **Indented Markdown Tree** (`# Root`, `## Main Branch`,
 * `### Sub-branch`, `#### Leaf`, `- bullet detail`), chosen over raw JSON so Arabic text,
 * LaTeX equations (`$...$`, `$$...$$`, `\frac{a}{b}`), and `max_tokens` mid-stream cutoffs
 * never crash or corrupt the output. Also supports pure indented bullet trees and a
 * **JSON tree fallback** if an LLM emits JSON despite prompt instructions.
 */
object MindMapTreeParser {

    enum class StickerTag(val id: String) {
        EXAM("exam"),
        WARNING("warning"),
        IDEA("idea"),
        FORMULA("formula"),
        STAR("star"),
        CHECK("check"),
    }

    /** Maximum tree depth: 0 (Root) -> 1 (Main Branch) -> 2 (Sub-branch) -> 3 (Leaf). */
    const val MAX_DEPTH = 3

    data class MindMapNode(
        val id: String,
        val title: String,
        val bullets: List<String> = emptyList(),
        val children: List<MindMapNode> = emptyList(),
        val stickers: List<StickerTag> = emptyList(),
        val figures: List<PdfFigureCropper.FigureTag> = emptyList(),
        val svgBlocks: List<String> = emptyList(),
    ) {
        /** Total number of nodes in this subtree (including self). */
        fun totalNodes(): Int = 1 + children.sumOf { it.totalNodes() }

        /** Maximum depth reached in this subtree (0 for a lone root). */
        fun maxDepth(current: Int = 0): Int =
            if (children.isEmpty()) current else children.maxOf { it.maxDepth(current + 1) }
    }

    data class OutlineEntry(
        val title: String,
        val level: Int,
        val page: Int = 0,
    )

    private class MutableNode(
        val title: String,
        val bullets: MutableList<String> = ArrayList(),
        val children: MutableList<MutableNode> = ArrayList(),
        val stickers: MutableList<StickerTag> = ArrayList(),
        val figures: MutableList<PdfFigureCropper.FigureTag> = ArrayList(),
        val svgBlocks: MutableList<String> = ArrayList(),
    )

    private val HEADING_REGEX = Regex("^\\s*(#{1,6})\\s+(.+?)\\s*#*$")
    private val BULLET_REGEX = Regex("^([ \\t]*)(?:[-*•+]|\\d+[.)])\\s+(.+)$")
    private val STICKER_REGEX = Regex("\\[sticker:(exam|warning|idea|formula|star|check)]", RegexOption.IGNORE_CASE)

    internal data class StickerExtraction(
        val text: String,
        val tags: List<StickerTag>,
        val figures: List<PdfFigureCropper.FigureTag> = emptyList(),
    )

    internal fun extractStickerTags(text: String): StickerExtraction {
        val tags = STICKER_REGEX.findAll(text)
            .mapNotNull { match -> StickerTag.entries.firstOrNull { it.id.equals(match.groupValues[1], ignoreCase = true) } }
            .distinct()
            .toList()
        val withoutStickers = STICKER_REGEX.replace(text, "")
        val figExtracted = PdfFigureCropper.extractFigureTags(withoutStickers)
        val clean = figExtracted.cleanedText.replace(Regex("[ \\t]{2,}"), " ").trim()
        return StickerExtraction(clean, tags, figExtracted.tags)
    }

    /**
     * Parses [raw] (Indented Markdown Tree, bullet tree, or JSON fallback) into a clean
     * [MindMapNode] hierarchy bounded to [MAX_DEPTH] (4 levels total).
     */
    fun parse(raw: String, fallbackTitle: String = "Mind Map"): MindMapNode {
        val cleaned = stripCodeFences(raw).trim()
        if (cleaned.isEmpty()) {
            return MindMapNode("n0", fallbackTitle.ifBlank { "Mind Map" })
        }

        // 1. JSON fallback if the model returned JSON instead of Markdown
        if (looksLikeJson(cleaned)) {
            parseJsonTree(cleaned, fallbackTitle)?.let { return it }
        }

        // 2. Check if Markdown headings (# / ## / ### / ####) exist
        val lines = normalizeMathBlocks(cleaned.lines())
        val hasHeadings = lines.any { HEADING_REGEX.matches(it) }
        val rootMutable = if (hasHeadings) {
            parseHeadingMarkdownTree(lines, fallbackTitle)
        } else {
            parseIndentedBulletTree(lines, fallbackTitle)
        }

        return freezeWithIds(rootMutable)
    }

    /**
     * Builds an offline [MindMapNode] tree directly from PDF outline items or Markdown headings,
     * requiring zero AI API calls.
     */
    fun fromOutlines(
        rootTitle: String,
        entries: List<OutlineEntry>,
    ): MindMapNode {
        val root = MutableNode(rootTitle.ifBlank { "Mind Map" })
        if (entries.isEmpty()) return freezeWithIds(root)

        val minLevel = entries.minOf { it.level }.coerceAtLeast(0)
        val stack = ArrayList<Pair<Int, MutableNode>>()
        stack.add(-1 to root)

        for (e in entries) {
            val title = e.title.trim()
            if (title.isEmpty()) continue
            val normDepth = (e.level - minLevel + 1).coerceIn(1, MAX_DEPTH + 1)
            val label = if (e.page > 0) "$title (p. ${e.page})" else title

            while (stack.size > 1 && stack.last().first >= normDepth) {
                stack.removeAt(stack.lastIndex)
            }
            val parent = stack.last().second
            if (normDepth > MAX_DEPTH) {
                parent.bullets.add(label)
            } else {
                val child = MutableNode(label)
                parent.children.add(child)
                stack.add(normDepth to child)
            }
        }
        return freezeWithIds(root)
    }

    /**
     * Serializes [root] back into clean Indented Markdown Tree syntax so the user can edit
     * the Mind Map in a text box and re-parse live.
     */
    fun toEditableMarkdown(root: MindMapNode): String {
        val sb = StringBuilder()
        fun emit(node: MindMapNode, depth: Int) {
            val hashes = "#".repeat((depth + 1).coerceIn(1, MAX_DEPTH + 1))
            sb.append(hashes).append(' ').append(node.title.trim())
            for (sticker in node.stickers) sb.append(" [sticker:").append(sticker.id).append(']')
            for (fig in node.figures) sb.append(' ').append(fig.toTagString())
            sb.append('\n')
            for (b in node.bullets) {
                val trimmed = b.trim()
                if (trimmed.isNotEmpty()) sb.append("- ").append(trimmed).append('\n')
            }
            for (svg in node.svgBlocks) {
                val trimmed = svg.trim()
                if (trimmed.isNotEmpty()) {
                    sb.append("```svg\n").append(trimmed).append("\n```\n")
                }
            }
            if (node.children.isNotEmpty()) sb.append('\n')
            for (c in node.children) {
                emit(c, depth + 1)
            }
        }
        emit(root, 0)
        return sb.toString().trimEnd()
    }

    // --- Markdown Tree Parsing ---

    private fun parseHeadingMarkdownTree(lines: List<String>, fallbackTitle: String): MutableNode {
        var root: MutableNode? = null
        // Stack holds (headingLevel 1..6, node, actualDepth 0..MAX_DEPTH)
        val stack = ArrayList<Triple<Int, MutableNode, Int>>()

        fun ensureRoot(): MutableNode {
            root?.let { return it }
            val created = MutableNode(fallbackTitle.ifBlank { "Mind Map" })
            root = created
            stack.add(Triple(1, created, 0))
            return created
        }

        var i = 0
        while (i < lines.size) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed == "---" || trimmed == "***") {
                i++
                continue
            }

            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val fenceChar = trimmed[0]
                var fenceLen = 0
                while (fenceLen < trimmed.length && trimmed[fenceLen] == fenceChar) fenceLen++
                val lang = trimmed.substring(fenceLen).trim()
                val buf = StringBuilder()
                i++
                while (i < lines.size) {
                    val closeTrim = lines[i].trim()
                    if (closeTrim.length >= fenceLen && closeTrim.all { it == fenceChar }) break
                    if (buf.isNotEmpty()) buf.append('\n')
                    buf.append(lines[i])
                    i++
                }
                if (i < lines.size) i++
                if (lang.equals("svg", ignoreCase = true) && buf.isNotBlank()) {
                    val target = stack.lastOrNull()?.second ?: ensureRoot()
                    target.svgBlocks.add(buf.toString().trim())
                }
                continue
            }

            val hm = HEADING_REGEX.matchEntire(rawLine)
            if (hm != null) {
                val level = hm.groupValues[1].length
                val extracted = extractStickerTags(hm.groupValues[2])
                val title = cleanHeadingText(extracted.text)
                if (title.isEmpty()) {
                    val target = stack.lastOrNull()?.second ?: ensureRoot()
                    target.stickers.addAll(extracted.tags)
                    target.figures.addAll(extracted.figures)
                    i++
                    continue
                }

                if (root == null) {
                    if (level == 1) {
                        val r = MutableNode(title).apply {
                            stickers.addAll(extracted.tags)
                            figures.addAll(extracted.figures)
                        }
                        root = r
                        stack.add(Triple(1, r, 0))
                        i++
                        continue
                    } else {
                        ensureRoot()
                    }
                }

                // If another H1 appears after root, treat it as a main branch (level 2) rather than losing it
                val effectiveLevel = if (level == 1 && stack.isNotEmpty()) 2 else level

                while (stack.size > 1 && stack.last().first >= effectiveLevel) {
                    stack.removeAt(stack.lastIndex)
                }
                val parentTriple = stack.last()
                val parentDepth = parentTriple.third
                val nextDepth = parentDepth + 1

                if (nextDepth > MAX_DEPTH) {
                    // Fold deeper headings safely into the depth-3 ancestor as a bold bullet
                    parentTriple.second.bullets.add("**$title**")
                    parentTriple.second.stickers.addAll(extracted.tags)
                    parentTriple.second.figures.addAll(extracted.figures)
                } else {
                    val child = MutableNode(title).apply {
                        stickers.addAll(extracted.tags)
                        figures.addAll(extracted.figures)
                    }
                    parentTriple.second.children.add(child)
                    stack.add(Triple(effectiveLevel, child, nextDepth))
                }
                i++
                continue
            }

            val bm = BULLET_REGEX.matchEntire(rawLine)
            if (bm != null) {
                val target = stack.lastOrNull()?.second ?: ensureRoot()
                val extracted = extractStickerTags(bm.groupValues[2].trim())
                target.stickers.addAll(extracted.tags)
                target.figures.addAll(extracted.figures)
                val bulletText = extracted.text
                if (bulletText.isNotEmpty()) {
                    target.bullets.add(bulletText)
                }
                i++
                continue
            }

            // Plain non-empty line (e.g., standalone LaTeX equation, [figure:...] tag, or continuation note)
            val target = stack.lastOrNull()?.second ?: ensureRoot()
            val extracted = extractStickerTags(trimmed)
            target.stickers.addAll(extracted.tags)
            target.figures.addAll(extracted.figures)
            if (extracted.text.isNotEmpty()) target.bullets.add(extracted.text)
            i++
        }

        return root ?: MutableNode(fallbackTitle.ifBlank { "Mind Map" })
    }

    private fun parseIndentedBulletTree(lines: List<String>, fallbackTitle: String): MutableNode {
        val root = MutableNode(fallbackTitle.ifBlank { "Mind Map" })
        // Stack holds (indentColumns, node, depth)
        val stack = ArrayList<Triple<Int, MutableNode, Int>>()
        stack.add(Triple(-1, root, 0))

        data class ParsedBullet(val indent: Int, val text: String, val stickers: List<StickerTag>)
        val parsedItems = ArrayList<ParsedBullet>()
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed == "---") continue
            val bm = BULLET_REGEX.matchEntire(rawLine)
            if (bm != null) {
                val indent = countIndent(bm.groupValues[1])
                val extracted = extractStickerTags(bm.groupValues[2].trim())
                if (extracted.text.isNotEmpty()) parsedItems.add(ParsedBullet(indent, extracted.text, extracted.tags))
            } else {
                // Non-bullet line: if before any bullets and root still has fallback title, adopt it as root
                if (parsedItems.isEmpty() && root.title == fallbackTitle) {
                    val extracted = extractStickerTags(trimmed)
                    val adopted = MutableNode(cleanHeadingText(extracted.text)).apply { stickers.addAll(extracted.tags) }
                    stack[0] = Triple(-1, adopted, 0)
                } else {
                    val extracted = extractStickerTags(trimmed)
                    if (extracted.text.isNotEmpty()) parsedItems.add(ParsedBullet(0, extracted.text, extracted.tags))
                }
            }
        }

        if (parsedItems.isEmpty()) return stack[0].second

        // If there is a single top-level bullet and all others are indented underneath it, promote it to root
        var startIdx = 0
        val minIndent = parsedItems.minOf { it.indent }
        val topCount = parsedItems.count { it.indent == minIndent }
        if (topCount == 1 && parsedItems[0].indent == minIndent && parsedItems.size > 1) {
            val promoted = MutableNode(cleanHeadingText(parsedItems[0].text)).apply {
                stickers.addAll(parsedItems[0].stickers)
            }
            stack[0] = Triple(minIndent, promoted, 0)
            startIdx = 1
        }

        for (i in startIdx until parsedItems.size) {
            val parsed = parsedItems[i]
            val indent = parsed.indent
            val text = parsed.text
            val nextIndent = parsedItems.getOrNull(i + 1)?.indent ?: -1
            val hasNestedChildren = nextIndent > indent

            while (stack.size > 1 && stack.last().first >= indent) {
                stack.removeAt(stack.lastIndex)
            }
            val parent = stack.last()
            val nextDepth = parent.third + 1

            if (nextDepth > MAX_DEPTH || (!hasNestedChildren && parent.third >= 2)) {
                parent.second.bullets.add(text)
                parent.second.stickers.addAll(parsed.stickers)
            } else {
                val node = MutableNode(cleanHeadingText(text)).apply { stickers.addAll(parsed.stickers) }
                parent.second.children.add(node)
                stack.add(Triple(indent, node, nextDepth))
            }
        }

        return stack[0].second
    }

    // --- JSON Fallback ---

    private fun looksLikeJson(text: String): Boolean {
        val first = text.firstOrNull() ?: return false
        return first == '{' || first == '['
    }

    private fun parseJsonTree(cleaned: String, fallbackTitle: String): MindMapNode? {
        val obj = parseJsonLenient(cleaned) ?: return null
        val rootMutable = jsonToMutable(obj, depth = 0, fallbackTitle = fallbackTitle)
        return freezeWithIds(rootMutable)
    }

    private fun parseJsonLenient(text: String): JSONObject? {
        // Direct parse
        runCatching { return JSONObject(text) }
        if (text.startsWith("[")) {
            runCatching {
                val arr = JSONArray(text)
                return JSONObject().put("title", "Mind Map").put("children", arr)
            }
        }
        // Extract first balanced JSON object block or auto-close a truncated JSON response
        val start = text.indexOf('{')
        if (start < 0) return null
        val slice = text.substring(start)
        val end = slice.lastIndexOf('}')
        if (end > 0) {
            runCatching { return JSONObject(slice.substring(0, end + 1)) }
        }
        // Attempt graceful bracket closing for truncated JSON
        val repaired = repairTruncatedJson(slice)
        return runCatching { JSONObject(repaired) }.getOrNull()
    }

    private fun repairTruncatedJson(slice: String): String {
        val sb = StringBuilder()
        var inString = false
        var escaped = false
        val opens = ArrayDeque<Char>()
        for (ch in slice) {
            sb.append(ch)
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> opens.addLast('}')
                    '[' -> opens.addLast(']')
                    '}', ']' -> if (opens.isNotEmpty() && opens.last() == ch) opens.removeLast()
                }
            }
        }
        if (inString) sb.append('"')
        // Strip dangling trailing comma or colon before closing
        var out = sb.toString().trimEnd()
        while (out.endsWith(",") || out.endsWith(":")) {
            out = out.dropLast(1).trimEnd()
        }
        val tail = StringBuilder(out)
        while (opens.isNotEmpty()) {
            tail.append(opens.removeLast())
        }
        return tail.toString()
    }

    private fun jsonToMutable(obj: JSONObject, depth: Int, fallbackTitle: String): MutableNode {
        val rawTitle = (
            obj.optString("title").ifBlank { null }
                ?: obj.optString("name").ifBlank { null }
                ?: obj.optString("label").ifBlank { null }
                ?: obj.optString("topic").ifBlank { null }
                ?: fallbackTitle
            ).trim()
        val extractedTitle = extractStickerTags(rawTitle)
        val node = MutableNode(extractedTitle.text.ifBlank { fallbackTitle }).apply { stickers.addAll(extractedTitle.tags) }

        val bulletsArr = obj.optJSONArray("bullets")
            ?: obj.optJSONArray("points")
            ?: obj.optJSONArray("details")
            ?: obj.optJSONArray("notes")
        if (bulletsArr != null) {
            for (i in 0 until bulletsArr.length()) {
                val extracted = extractStickerTags(bulletsArr.optString(i).trim())
                node.stickers.addAll(extracted.tags)
                if (extracted.text.isNotEmpty()) node.bullets.add(extracted.text)
            }
        }

        val childrenArr = obj.optJSONArray("children")
            ?: obj.optJSONArray("branches")
            ?: obj.optJSONArray("subtopics")
            ?: obj.optJSONArray("nodes")
        if (childrenArr != null) {
            for (i in 0 until childrenArr.length()) {
                val item = childrenArr.opt(i) ?: continue
                when (item) {
                    is JSONObject -> {
                        if (depth >= MAX_DEPTH) {
                            flattenIntoBullets(item, node)
                        } else {
                            node.children.add(jsonToMutable(item, depth + 1, "Branch ${i + 1}"))
                        }
                    }
                    is String -> {
                        val extracted = extractStickerTags(item.trim())
                        node.stickers.addAll(extracted.tags)
                        if (extracted.text.isNotEmpty()) node.bullets.add(extracted.text)
                    }
                }
            }
        }
        return node
    }

    private fun flattenIntoBullets(obj: JSONObject, node: MutableNode) {
        val extractedTitle = extractStickerTags(obj.optString("title").ifBlank { obj.optString("name") }.trim())
        node.stickers.addAll(extractedTitle.tags)
        if (extractedTitle.text.isNotEmpty()) node.bullets.add("**${extractedTitle.text}**")
        val bullets = obj.optJSONArray("bullets") ?: obj.optJSONArray("points")
        if (bullets != null) {
            for (i in 0 until bullets.length()) {
                val extracted = extractStickerTags(bullets.optString(i).trim())
                node.stickers.addAll(extracted.tags)
                if (extracted.text.isNotEmpty()) node.bullets.add(extracted.text)
            }
        }
        val children = obj.optJSONArray("children") ?: obj.optJSONArray("branches")
        if (children != null) {
            for (i in 0 until children.length()) {
                val c = children.optJSONObject(i)
                if (c != null) flattenIntoBullets(c, node)
            }
        }
    }

    // --- Helpers ---

    /** Joins multi-line display LaTeX blocks (`$$ ... $$`) onto a single bullet line so they stay intact. */
    private fun normalizeMathBlocks(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var inDisplayMath = false
        val mathBuf = StringBuilder()
        for (line in lines) {
            val trimmed = line.trim()
            if (!inDisplayMath) {
                if (trimmed == "$$") {
                    inDisplayMath = true
                    mathBuf.setLength(0)
                    mathBuf.append("$$")
                } else {
                    out.add(line)
                }
            } else {
                if (trimmed == "$$") {
                    mathBuf.append(" $$")
                    out.add("- ${mathBuf.toString().trim()}")
                    inDisplayMath = false
                } else {
                    if (mathBuf.length > 2) mathBuf.append(' ')
                    mathBuf.append(trimmed)
                }
            }
        }
        // Truncated display math block: still preserve what arrived
        if (inDisplayMath && mathBuf.length > 2) {
            mathBuf.append(" $$")
            out.add("- ${mathBuf.toString().trim()}")
        }
        return out
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) return trimmed.removePrefix("```").removeSuffix("```").trim()
        val fenceHeader = trimmed.substring(3, firstNewline).trim().lowercase()
        // Never strip an inner ```svg block that happens to sit at the start of an input snippet
        if (fenceHeader == "svg") return trimmed
        val body = trimmed.substring(firstNewline + 1)
        if (!body.trimEnd().endsWith("```")) return body.trim()
        val closingFence = body.lastIndexOf("```")
        return if (closingFence >= 0) body.substring(0, closingFence).trim() else body.trim()
    }

    private fun countIndent(ws: String): Int {
        var cols = 0
        for (ch in ws) cols += if (ch == '\t') 4 else 1
        return cols
    }

    private fun cleanHeadingText(raw: String): String =
        raw.trim().removePrefix("**").removeSuffix("**").trim()

    private fun freezeWithIds(root: MutableNode): MindMapNode {
        var counter = 0
        fun freeze(m: MutableNode): MindMapNode {
            val id = "n${counter++}"
            return MindMapNode(
                id = id,
                title = m.title.ifBlank { "Topic" },
                bullets = m.bullets.filter { it.isNotBlank() }.distinct(),
                children = m.children.map { freeze(it) },
                stickers = m.stickers.distinct(),
                figures = m.figures.distinct(),
                svgBlocks = m.svgBlocks.filter { it.isNotBlank() }.distinct(),
            )
        }
        return freeze(root)
    }

    /** Returns a copy of [root] with [figure] appended to the node matching [targetNodeId] (or root if not found). */
    fun attachFigureToNode(
        root: MindMapNode,
        targetNodeId: String?,
        figure: PdfFigureCropper.FigureTag,
    ): MindMapNode {
        val effectiveTargetId = targetNodeId ?: root.id
        var matched = false
        fun walk(n: MindMapNode): MindMapNode {
            val updatedChildren = n.children.map(::walk)
            return if (n.id == effectiveTargetId) {
                matched = true
                n.copy(figures = (n.figures + figure).distinct(), children = updatedChildren)
            } else {
                n.copy(children = updatedChildren)
            }
        }
        val res = walk(root)
        return if (matched) res else res.copy(figures = (res.figures + figure).distinct())
    }
}
