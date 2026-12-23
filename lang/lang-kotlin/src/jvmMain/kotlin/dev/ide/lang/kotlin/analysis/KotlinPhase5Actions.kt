package dev.ide.lang.kotlin.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtConstantExpression
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedDeclaration
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtPrefixExpression
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtValueArgumentName
import dev.ide.kotlin.syntax.psi.descendants
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.parse.KotlinDomNode

private val KOTLIN_LANG = setOf(KotlinLanguageBackend.LANGUAGE_ID)

/**
 * Extract a primitive or string literal under the caret into a `private const val`.
 *
 * Placement adapts to context:
 * - inside a named `object` or `companion object`: inserted inside its body;
 * - inside a regular class with an existing `companion object`: inserted inside its companion;
 * - inside a top-level regular class without a companion: creates a `companion object { ... }` at the end of the class;
 * - top-level function / property: inserted at file scope just before the enclosing top-level declaration.
 */
class KotlinExtractConstantActionProvider : ActionProvider {
    override val languages = KOTLIN_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val primary = (ctx.node as? KotlinDomNode)?.psi ?: return emptyList()
        val text = ctx.target.parsed.text()
        val literal = findExtractableLiteral(primary, ctx.range.start, ctx.range.end, text)
            ?: if (ctx.range.start == ctx.range.end && ctx.range.start > 0) {
                val leftPsi = (ctx.target.parsed.nodeAt(ctx.range.start - 1) as? KotlinDomNode)?.psi
                leftPsi?.let { findExtractableLiteral(it, ctx.range.start - 1, ctx.range.start, text) }
            } else {
                null
            }
            ?: return emptyList()
        val rawText = text.subSequence(literal.textRange.startOffset, literal.textRange.endOffset).toString().trim()
        if (rawText == "null" || rawText.isEmpty()) return emptyList()

        // Already a `const val` initializer: extracting it into another `const val` is redundant.
        val owningProp = parentPropertyOfInitializer(literal)
        if (owningProp != null && owningProp.hasModifier(KtTokens.CONST_KEYWORD)) return emptyList()

        val placement = findPlacement(literal, text) ?: return emptyList()
        val constName = freshConstantName(rawText, text)

        return listOf(object : QuickFix {
            override val title = "Extract constant '$constName'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val edits = listOf(
                    DocumentEdit(
                        offset = literal.textRange.startOffset,
                        oldLength = literal.textRange.length,
                        newText = constName,
                    ),
                    placement.insertEdit(constName, rawText),
                )
                return WorkspaceEdit.of(ctx2.target.file, *edits.toTypedArray())
            }
        })
    }

    private sealed interface Placement {
        fun insertEdit(name: String, literalText: String): DocumentEdit

        class InsideObject(val afterBraceOffset: Int, val memberIndent: String) : Placement {
            override fun insertEdit(name: String, literalText: String): DocumentEdit =
                DocumentEdit(afterBraceOffset, 0, "\n${memberIndent}private const val $name = $literalText")
        }

        class NewCompanionAtEnd(val beforeClosingBraceOffset: Int, val classIndent: String, val needsLeadingNewline: Boolean) : Placement {
            override fun insertEdit(name: String, literalText: String): DocumentEdit {
                val memberIndent = "$classIndent    "
                val innerIndent = "$memberIndent    "
                val prefix = if (needsLeadingNewline) "\n" else ""
                val block = "${prefix}${memberIndent}companion object {\n${innerIndent}private const val $name = $literalText\n${memberIndent}}\n$classIndent"
                return DocumentEdit(beforeClosingBraceOffset, 0, block)
            }
        }

        class TopLevelBefore(val offset: Int, val indent: String) : Placement {
            override fun insertEdit(name: String, literalText: String): DocumentEdit =
                DocumentEdit(offset, 0, "private const val $name = $literalText\n$indent")
        }
    }

    private fun findExtractableLiteral(psi: KtElement, start: Int, end: Int, text: CharSequence): KtExpression? {
        var cur: KtElement? = psi
        while (cur != null) {
            if (cur is KtStringTemplateExpression && cur.isPlain) {
                val r = cur.textRange
                if (start <= r.endOffset && end >= r.startOffset) return cur
            }
            if (cur is KtConstantExpression) {
                val parentPrefix = cur.parent as? KtPrefixExpression
                if (parentPrefix != null) {
                    val pText = text.subSequence(parentPrefix.textRange.startOffset, parentPrefix.textRange.endOffset).toString().trim()
                    if ((pText.startsWith("-") || pText.startsWith("+")) && parentPrefix.baseExpression == cur) {
                        return parentPrefix
                    }
                }
                return cur
            }
            if (cur is KtBlockExpression || cur is KtDeclaration) break
            cur = cur.parent
        }
        return null
    }

    private fun parentPropertyOfInitializer(expr: KtExpression): KtProperty? {
        val prop = expr.parent as? KtProperty ?: return null
        return if (prop.initializer == expr) prop else null
    }

    private fun findPlacement(expr: KtExpression, text: CharSequence): Placement? {
        var cur: KtElement? = expr.parent
        var lastTopDecl: KtDeclaration? = null
        while (cur != null) {
            when (cur) {
                is KtObjectDeclaration -> {
                    if (!cur.isObjectLiteral()) {
                        val body = cur.body ?: return null
                        val lBrace = body.lBrace ?: return null
                        val baseIndent = lineIndent(text, cur.textRange.startOffset)
                        return Placement.InsideObject(lBrace.textRange.endOffset, "$baseIndent    ")
                    }
                }
                is KtClass -> {
                    val isTopOrMemberClass = cur.parent is KtFile || cur.parent is KtClassBody
                    if (isTopOrMemberClass && !cur.isInner() && !cur.isAnnotation()) {
                        val companion = cur.companionObjects.firstOrNull()
                        if (companion != null) {
                            val cLBrace = companion.body?.lBrace
                            if (cLBrace != null) {
                                val cIndent = lineIndent(text, companion.textRange.startOffset)
                                return Placement.InsideObject(cLBrace.textRange.endOffset, "$cIndent    ")
                            }
                        }
                        val body = cur.body ?: return null
                        val rBrace = body.rBrace ?: return null
                        val classIndent = lineIndent(text, cur.textRange.startOffset)
                        var idx = rBrace.textRange.startOffset - 1
                        while (idx >= 0 && text[idx].isWhitespace() && text[idx] != '\n') idx--
                        val needsLeadingNewline = idx >= 0 && text[idx] != '{' && text[idx] != '\n'
                        // Insert cleanly before closing brace on its own line.
                        val lineStart = lineStartOffset(text, rBrace.textRange.startOffset)
                        val replaceLen = rBrace.textRange.startOffset - lineStart
                        return if (replaceLen >= 0 && text.subSequence(lineStart, rBrace.textRange.startOffset).isBlank()) {
                            // Anchor before closing line whitespace so indentation matches exactly.
                            Placement.NewCompanionAtEnd(lineStart, classIndent, needsLeadingNewline)
                        } else {
                            Placement.NewCompanionAtEnd(rBrace.textRange.startOffset, classIndent, needsLeadingNewline = true)
                        }
                    }
                }
                is KtDeclaration -> {
                    if (cur.parent is KtFile) lastTopDecl = cur
                }
            }
            cur = cur.parent
        }
        val top = lastTopDecl ?: return null
        val indent = lineIndent(text, top.textRange.startOffset)
        return Placement.TopLevelBefore(top.textRange.startOffset, indent)
    }
}

/**
 * Safely delete an unused local variable or `private` function/property within the current file.
 */
class KotlinSafeDeleteActionProvider : ActionProvider {
    override val languages = KOTLIN_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val psi = (ctx.node as? KotlinDomNode)?.psi ?: return emptyList()
        val decl = declarationOnCaret(psi, ctx.range.start) ?: return emptyList()
        val name = decl.name ?: return emptyList()
        if (!isEligibleForSafeDelete(decl)) return emptyList()
        if (hasUsages(decl, name)) return emptyList()

        return listOf(object : QuickFix {
            override val title = "Safe delete '$name'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val text = ctx2.target.parsed.text()
                val (from, to) = removableSpan(decl.textRange.startOffset, decl.textRange.endOffset, text)
                return WorkspaceEdit.of(ctx2.target.file, DocumentEdit(from, to - from, ""))
            }
        })
    }

    private fun declarationOnCaret(psi: KtElement, offset: Int): KtNamedDeclaration? {
        var cur: KtElement? = psi
        while (cur != null) {
            if (cur is KtProperty || cur is KtNamedFunction) {
                val decl = cur as KtNamedDeclaration
                val id = decl.nameIdentifier ?: return null
                return if (offset in id.textRange.startOffset..id.textRange.endOffset) decl else null
            }
            if (cur is KtBlockExpression || cur is KtClassOrObject || cur is KtFile) break
            cur = cur.parent
        }
        return null
    }

    private fun isEligibleForSafeDelete(decl: KtNamedDeclaration): Boolean {
        if (decl.hasModifier(KtTokens.OVERRIDE_KEYWORD) || decl.hasModifier(KtTokens.ACTUAL_KEYWORD) || decl.hasModifier(KtTokens.EXPECT_KEYWORD)) {
            return false
        }
        val header = decl.text
        if ("@Preview" in header || "@Test" in header) return false
        if (decl is KtProperty && decl.parent is KtBlockExpression) {
            return !decl.isVar || decl.initializer != null
        }
        val validParent = decl.parent is KtFile || decl.parent is KtClassBody
        return validParent && decl.hasModifier(KtTokens.PRIVATE_KEYWORD)
    }

    private fun hasUsages(decl: KtNamedDeclaration, name: String): Boolean {
        val declStart = decl.textRange.startOffset
        val declEnd = decl.textRange.endOffset
        if (decl is KtProperty && decl.parent is KtBlockExpression) {
            val block = decl.parent as KtBlockExpression
            for (el in block.descendants()) {
                if (el.textRange.startOffset < declEnd) continue
                if (el is KtNamedDeclaration && el.nameIdentifier?.text?.removeSurrounding("`") == name) {
                    // Shadowed downstream; still check nothing before shadow read it
                    break
                }
                if (el is KtNameReferenceExpression && el.getReferencedName() == name) {
                    val parent = el.parent
                    if (parent is KtValueArgumentName) continue
                    val q = parent as? KtQualifiedExpression
                    if (q != null && q.textRange.startOffset != el.textRange.startOffset) continue
                    return true
                }
            }
            return false
        }

        val scope: KtElement = when (val p = decl.parent) {
            is KtClassBody -> (p.parent as? KtClassOrObject)?.takeIf { !(it is KtObjectDeclaration && it.isCompanion()) }
                ?: p.containingKtFile
            is KtFile -> p
            else -> decl.containingKtFile
        }
        for (el in scope.descendants()) {
            if (el.textRange.startOffset >= declStart && el.textRange.endOffset <= declEnd) continue
            if (el is KtNameReferenceExpression && el.getReferencedName() == name) {
                if (el.parent is KtValueArgumentName) continue
                return true
            }
        }
        return false
    }
}

internal fun freshConstantName(rawLiteral: String, allText: CharSequence): String {
    val unquoted = rawLiteral.trim()
        .removePrefix("-")
        .removePrefix("+")
        .trim('"')
        .trim('\'')
    val candidate = when {
        unquoted == "true" || unquoted == "false" -> "DEFAULT_FLAG"
        rawLiteral.startsWith("\"") -> {
            val words = unquoted
                .replace(Regex("https?://"), "")
                .split(Regex("[^A-Za-z0-9]+"))
                .filter { it.isNotBlank() }
                .take(4)
                .joinToString("_") { it.uppercase() }
            val cleaned = words.ifBlank { "STRING_CONST" }
            if (cleaned.first().isDigit()) "CONST_$cleaned" else cleaned
        }
        else -> {
            val num = unquoted.replace(Regex("[^A-Za-z0-9]"), "_").trim('_').uppercase()
            if (num.isBlank()) "CONST_VALUE" else "CONST_$num"
        }
    }.take(32)
    var name = candidate
    var i = 2
    while (Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(allText)) {
        name = "${candidate}_$i"
        i++
        if (i > 99) break
    }
    return name
}

private fun lineStartOffset(text: CharSequence, offset: Int): Int {
    var start = offset.coerceIn(0, text.length)
    while (start > 0 && text[start - 1] != '\n') start--
    return start
}

private fun lineIndent(text: CharSequence, offset: Int): String {
    val start = lineStartOffset(text, offset)
    val sb = StringBuilder()
    var i = start
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) {
        sb.append(text[i])
        i++
    }
    return sb.toString()
}

private fun removableSpan(start: Int, end: Int, text: CharSequence): Pair<Int, Int> {
    var lineStart = lineStartOffset(text, start)
    var lineEnd = end.coerceIn(0, text.length)
    while (lineEnd < text.length && text[lineEnd] != '\n') lineEnd++
    if (!text.subSequence(lineStart, start).isBlank() || !text.subSequence(end, lineEnd).isBlank()) {
        return start to end
    }
    var to = if (lineEnd < text.length) lineEnd + 1 else lineEnd
    var next = to
    while (next < text.length && (text[next] == ' ' || text[next] == '\t')) next++
    if (next < text.length && text[next] == '\n') to = next + 1
    if (lineStart > 0 && to == text.length && text[lineStart - 1] == '\n') lineStart--
    return lineStart to to
}
