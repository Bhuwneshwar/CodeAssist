package dev.ide.lang.java.analysis

import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiDeclarationStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiRecursiveElementVisitor
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.util.PsiTreeUtil
import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.lang.LanguageId
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.java.parse.JavaParsedFile
import dev.ide.psi.IntellijPsiHost

private val JAVA_LANG = setOf(LanguageId("java"))

/**
 * Extract a Java literal (`"..."`, `42`, `-1L`, `3.14f`, `true`) into a `private static final` constant
 * inside the enclosing class.
 */
internal class JavaExtractConstantActionProvider : ActionProvider {
    override val languages = JAVA_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val proposal = IntellijPsiHost.withParseLock {
            val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
            val text = file.text
            val len = text.length
            if (len == 0) return@withParseLock null
            val el = file.findElementAt(ctx.range.start.coerceIn(0, (len - 1).coerceAtLeast(0)))
                ?: return@withParseLock null
            val literal = findExtractableLiteral(el)
                ?: if (ctx.range.start == ctx.range.end && ctx.range.start > 0) {
                    file.findElementAt(ctx.range.start - 1)?.let { findExtractableLiteral(it) }
                } else {
                    null
                }
                ?: return@withParseLock null
            val rawText = literal.text.trim()
            if (rawText == "null" || rawText.isEmpty()) return@withParseLock null

            // Do not extract an expression that is already the initializer of a static final constant.
            val parentField = literal.parent as? PsiField
            if (parentField != null &&
                parentField.initializer == literal &&
                parentField.hasModifierProperty(PsiModifier.STATIC) &&
                parentField.hasModifierProperty(PsiModifier.FINAL)
            ) {
                return@withParseLock null
            }

            val cls = findStaticConstantHostClass(literal) ?: return@withParseLock null
            val lBrace = cls.lBrace ?: return@withParseLock null
            val javaType = inferJavaConstantType(literal) ?: return@withParseLock null
            val name = freshJavaConstantName(rawText, text)
            val classIndent = lineIndent(text, cls.textRange.startOffset)
            Proposal(
                name = name,
                type = javaType,
                rawText = rawText,
                literalStart = literal.textRange.startOffset,
                literalLength = literal.textRange.length,
                insertOffset = lBrace.textRange.endOffset,
                memberIndent = "$classIndent    ",
            )
        } ?: return emptyList()

        return listOf(object : QuickFix {
            override val title = "Extract constant '${proposal.name}'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val decl = "\n${proposal.memberIndent}private static final ${proposal.type} ${proposal.name} = ${proposal.rawText};"
                return WorkspaceEdit.of(
                    ctx2.target.file,
                    DocumentEdit(proposal.literalStart, proposal.literalLength, proposal.name),
                    DocumentEdit(proposal.insertOffset, 0, decl),
                )
            }
        })
    }

    private class Proposal(
        val name: String,
        val type: String,
        val rawText: String,
        val literalStart: Int,
        val literalLength: Int,
        val insertOffset: Int,
        val memberIndent: String,
    )

    private fun findExtractableLiteral(el: PsiElement): PsiExpression? {
        val lit = PsiTreeUtil.getParentOfType(el, PsiLiteralExpression::class.java, false) ?: return null
        val prefix = lit.parent as? PsiPrefixExpression
        if (prefix != null && prefix.operand == lit && prefix.operationSign.text in setOf("-", "+")) {
            return prefix
        }
        return lit
    }

    private fun findStaticConstantHostClass(el: PsiElement): PsiClass? {
        var cur: PsiElement? = el.parent
        while (cur != null) {
            if (cur is PsiClass && cur !is PsiTypeParameter && cur !is PsiAnonymousClass) {
                val staticAllowed = cur.containingClass == null || cur.hasModifierProperty(PsiModifier.STATIC)
                if (staticAllowed && !cur.isInterface && !cur.isEnum && !cur.isAnnotationType) {
                    return cur
                }
            }
            cur = cur.parent
        }
        return null
    }

    private fun inferJavaConstantType(expr: PsiExpression): String? {
        val t = expr.text.trim()
        return when {
            t.startsWith("\"") -> "String"
            t.startsWith("'") -> "char"
            t == "true" || t == "false" -> "boolean"
            t.endsWith("L") || t.endsWith("l") -> "long"
            t.endsWith("f") || t.endsWith("F") -> "float"
            t.endsWith("d") || t.endsWith("D") || '.' in t -> "double"
            else -> "int"
        }
    }
}

/**
 * Safely delete an unused local variable or unused `private` field/method in the current file.
 */
internal class JavaSafeDeleteActionProvider : ActionProvider {
    override val languages = JAVA_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val targetInfo = IntellijPsiHost.withParseLock {
            val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
            val text = file.text
            val len = text.length
            if (len == 0) return@withParseLock null
            val el = file.findElementAt(ctx.range.start.coerceIn(0, (len - 1).coerceAtLeast(0)))
                ?: return@withParseLock null
            val owner = PsiTreeUtil.getParentOfType(el, PsiNameIdentifierOwner::class.java, false)
                ?: return@withParseLock null
            val id = owner.nameIdentifier ?: return@withParseLock null
            if (ctx.range.start !in id.textRange.startOffset..id.textRange.endOffset) return@withParseLock null
            val name = owner.name ?: return@withParseLock null

            when (owner) {
                is PsiLocalVariable -> {
                    val declStmt = owner.parent as? PsiDeclarationStatement ?: return@withParseLock null
                    if (declStmt.declaredElements.size != 1) return@withParseLock null
                    val block = declStmt.parent as? PsiCodeBlock ?: return@withParseLock null
                    if (hasLocalUsages(owner, name, block, declStmt.textRange.endOffset)) return@withParseLock null
                    val (from, to) = removableSpan(declStmt.textRange.startOffset, declStmt.textRange.endOffset, text)
                    TargetInfo(name, from, to - from)
                }
                is PsiField, is PsiMethod -> {
                    val isPrivate = when (owner) {
                        is PsiField -> owner.hasModifierProperty(PsiModifier.PRIVATE)
                        is PsiMethod -> !owner.isConstructor && owner.hasModifierProperty(PsiModifier.PRIVATE)
                        else -> false
                    }
                    if (!isPrivate) return@withParseLock null
                    val modList = when (owner) {
                        is PsiField -> owner.modifierList
                        is PsiMethod -> owner.modifierList
                        else -> null
                    }
                    if (modList?.annotations?.any { it.qualifiedName?.endsWith(".Test") == true || it.text.contains("Override") } == true) {
                        return@withParseLock null
                    }
                    val scope = PsiTreeUtil.getTopmostParentOfType(owner, PsiClass::class.java)
                        ?: PsiTreeUtil.getParentOfType(owner, PsiClass::class.java)
                        ?: return@withParseLock null
                    if (hasMemberUsages(owner, name, scope)) return@withParseLock null
                    val (from, to) = removableSpan(owner.textRange.startOffset, owner.textRange.endOffset, text)
                    TargetInfo(name, from, to - from)
                }
                else -> null
            }
        } ?: return emptyList()

        return listOf(object : QuickFix {
            override val title = "Safe delete '${targetInfo.name}'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit =
                WorkspaceEdit.of(ctx2.target.file, DocumentEdit(targetInfo.from, targetInfo.len, ""))
        })
    }

    private class TargetInfo(val name: String, val from: Int, val len: Int)

    private fun hasLocalUsages(variable: PsiLocalVariable, name: String, block: PsiCodeBlock, afterOffset: Int): Boolean {
        var found = false
        block.accept(object : PsiRecursiveElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (found) return
                if (element is PsiJavaCodeReferenceElement &&
                    element.textRange.startOffset >= afterOffset &&
                    element.referenceName == name
                ) {
                    val resolved = runCatching { element.resolve() }.getOrNull()
                    if (resolved == null || resolved == variable) {
                        found = true
                        return
                    }
                }
                super.visitElement(element)
            }
        })
        return found
    }

    private fun hasMemberUsages(member: PsiElement, name: String, scope: PsiClass): Boolean {
        var found = false
        val start = member.textRange.startOffset
        val end = member.textRange.endOffset
        scope.accept(object : PsiRecursiveElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (found) return
                val r = element.textRange
                if (r.startOffset >= start && r.endOffset <= end) return
                if (element is PsiJavaCodeReferenceElement && element.referenceName == name) {
                    val resolved = runCatching { element.resolve() }.getOrNull()
                    if (resolved == null || resolved == member) {
                        found = true
                        return
                    }
                }
                super.visitElement(element)
            }
        })
        return found
    }
}

private fun freshJavaConstantName(rawLiteral: String, allText: String): String {
    val unquoted = rawLiteral.trim().removePrefix("-").removePrefix("+").trim('"').trim('\'')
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

private fun lineIndent(text: String, offset: Int): String {
    val lineStart = if (offset <= 0) 0 else text.lastIndexOf('\n', offset - 1) + 1
    var end = lineStart
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
    return text.substring(lineStart, end)
}

private fun removableSpan(start: Int, end: Int, text: String): Pair<Int, Int> {
    var lineStart = if (start <= 0) 0 else text.lastIndexOf('\n', start - 1) + 1
    var lineEnd = text.indexOf('\n', end).let { if (it < 0) text.length else it }
    if (!text.substring(lineStart, start).isBlank() || !text.substring(end, lineEnd).isBlank()) {
        return start to end
    }
    var to = if (lineEnd < text.length) lineEnd + 1 else lineEnd
    var next = to
    while (next < text.length && (text[next] == ' ' || text[next] == '\t')) next++
    if (next < text.length && text[next] == '\n') to = next + 1
    if (lineStart > 0 && to == text.length && text[lineStart - 1] == '\n') lineStart--
    return lineStart to to
}
