package dev.ide.lang.java.analysis

import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiBinaryExpression
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiDeclarationStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPostfixExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiRecursiveElementVisitor
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiUnaryExpression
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

private val JAVA_WAVE1_LANG = setOf(LanguageId("java"))

/**
 * Extract an expression into a typed Java 8 local variable declared right before the enclosing statement.
 */
internal class JavaExtractVariableActionProvider : ActionProvider {
    override val languages = JAVA_WAVE1_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val proposal = IntellijPsiHost.withParseLock {
            val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
            val text = file.text
            if (text.isEmpty()) return@withParseLock null

            val expr = findTargetExpression(file, text, ctx.range.start, ctx.range.end) ?: return@withParseLock null
            if (expr is PsiAssignmentExpression) return@withParseLock null
            if (isAssignmentLhs(expr)) return@withParseLock null
            if (isInsideShortCircuitRisk(expr)) return@withParseLock null

            val stmt = PsiTreeUtil.getParentOfType(expr, PsiStatement::class.java, false) ?: return@withParseLock null
            val block = stmt.parent as? PsiCodeBlock ?: return@withParseLock null
            if (stmt is PsiExpressionStatement && stmt.expression == expr) return@withParseLock null
            if (expr.textRange.startOffset <= stmt.textRange.startOffset && expr.textRange.endOffset >= stmt.textRange.endOffset) {
                return@withParseLock null
            }

            val exprType = runCatching { expr.type }.getOrNull() ?: return@withParseLock null
            val typeText = exprType.presentableText.trim()
            if (typeText.isEmpty() || typeText == "void" || typeText == "null" || typeText == "<nulltype>") {
                return@withParseLock null
            }
            val exprText = expr.text.trim()
            if (exprText.isEmpty()) return@withParseLock null

            val name = freshLocalName(expr, typeText, block)
            val indent = lineIndent(text, stmt.textRange.startOffset)
            Proposal(
                name = name,
                type = typeText,
                exprText = exprText,
                exprStart = expr.textRange.startOffset,
                exprLength = expr.textRange.length,
                stmtStart = stmt.textRange.startOffset,
                indent = indent,
            )
        } ?: return emptyList()

        return listOf(object : QuickFix {
            override val title = "Extract variable '${proposal.name}'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val decl = "${proposal.type} ${proposal.name} = ${proposal.exprText};\n${proposal.indent}"
                return WorkspaceEdit.of(
                    ctx2.target.file,
                    DocumentEdit(proposal.exprStart, proposal.exprLength, proposal.name),
                    DocumentEdit(proposal.stmtStart, 0, decl),
                )
            }
        })
    }

    private class Proposal(
        val name: String,
        val type: String,
        val exprText: String,
        val exprStart: Int,
        val exprLength: Int,
        val stmtStart: Int,
        val indent: String,
    )

    private fun findTargetExpression(file: com.intellij.psi.PsiFile, text: String, rawStart: Int, rawEnd: Int): PsiExpression? {
        if (rawStart < rawEnd) {
            var s = rawStart.coerceIn(0, text.length)
            var e = rawEnd.coerceIn(s, text.length)
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (s >= e) return null
            val startEl = file.findElementAt(s) ?: return null
            var cur: PsiElement? = startEl
            while (cur != null) {
                if (cur is PsiExpression && cur.textRange.startOffset == s && cur.textRange.endOffset == e) {
                    return cur
                }
                if (cur.textRange.startOffset < s || cur.textRange.endOffset > e) break
                cur = cur.parent
            }
            return null
        }

        val off = rawStart.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        val el = file.findElementAt(off) ?: return null
        var cur: PsiElement? = el
        while (cur != null) {
            if (cur is PsiExpression && cur !is PsiReferenceExpression && cur !is PsiParenthesizedExpression) {
                return cur
            }
            if (cur is PsiStatement || cur is PsiCodeBlock) break
            cur = cur.parent
        }
        return null
    }

    private fun isAssignmentLhs(expr: PsiExpression): Boolean {
        val assign = expr.parent as? PsiAssignmentExpression ?: return false
        return assign.lExpression == expr
    }

    private fun isInsideShortCircuitRisk(expr: PsiExpression): Boolean {
        var cur: PsiElement? = expr
        var p = expr.parent
        while (p != null && p !is PsiStatement) {
            if (p is PsiConditionalExpression && p.condition != cur) return true
            if (p is PsiBinaryExpression && p.rOperand == cur && p.operationSign.text in setOf("&&", "||")) return true
            if (p is PsiPolyadicExpression && cur is PsiExpression && p.operands.firstOrNull() != cur &&
                p.getTokenBeforeOperand(cur)?.text in setOf("&&", "||")
            ) return true
            cur = p
            p = p.parent
        }
        return false
    }

    private fun freshLocalName(expr: PsiExpression, typeText: String, block: PsiCodeBlock): String {
        val raw = when (expr) {
            is PsiMethodCallExpression -> {
                val mName = expr.methodExpression.referenceName ?: "value"
                when {
                    mName.startsWith("get") && mName.length > 3 && mName[3].isUpperCase() ->
                        mName.removePrefix("get").replaceFirstChar { it.lowercaseChar() }
                    mName.startsWith("is") && mName.length > 2 && mName[2].isUpperCase() ->
                        mName.removePrefix("is").replaceFirstChar { it.lowercaseChar() }
                    else -> mName
                }
            }
            is PsiNewExpression -> expr.classReference?.referenceName?.replaceFirstChar { it.lowercaseChar() } ?: "instance"
            else -> when (typeText) {
                "String" -> "text"
                "boolean" -> "flag"
                "int", "long", "short", "byte" -> "value"
                "double", "float" -> "amount"
                else -> typeText.substringBefore('<').substringAfterLast('.').replaceFirstChar { it.lowercaseChar() }
            }
        }
        val cleanBase = raw.filter { it.isLetterOrDigit() || it == '_' }
            .ifBlank { "value" }
            .let { if (it.first().isDigit()) "v$it" else it }
            .let { if (it in JAVA_KEYWORDS) "${it}Value" else it }

        val taken = HashSet<String>()
        val scope: PsiElement = PsiTreeUtil.getParentOfType(block, PsiMethod::class.java) ?: block
        scope.accept(object : PsiRecursiveElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element is PsiLocalVariable) element.name.let { taken += it }
                else if (element is PsiParameter) element.name.let { taken += it }
                super.visitElement(element)
            }
        })
        var candidate = cleanBase
        var i = 2
        while (candidate in taken) {
            candidate = "$cleanBase$i"
            i++
            if (i > 99) break
        }
        return candidate
    }
}

/**
 * Extract a selected Java expression or complete statement(s) inside a method into a `private` helper method.
 */
internal class JavaExtractMethodActionProvider : ActionProvider {
    override val languages = JAVA_WAVE1_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        if (ctx.range.start >= ctx.range.end) return emptyList()
        val proposal = IntellijPsiHost.withParseLock {
            val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
            val text = file.text
            var s = ctx.range.start.coerceIn(0, text.length)
            var e = ctx.range.end.coerceIn(s, text.length)
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (s >= e) return@withParseLock null

            val expr = exactExpression(file, s, e)
            if (expr != null && expr !is PsiAssignmentExpression) {
                val method = PsiTreeUtil.getParentOfType(expr, PsiMethod::class.java, false) ?: return@withParseLock null
                val cls = method.containingClass ?: return@withParseLock null
                val exprType = runCatching { expr.type }.getOrNull()?.presentableText?.trim() ?: return@withParseLock null
                if (exprType.isEmpty() || exprType == "void" || exprType == "null" || exprType == "<nulltype>") {
                    return@withParseLock null
                }
                val params = collectCapturedLocals(listOf(expr), s, method) ?: return@withParseLock null
                val isStatic = method.hasModifierProperty(PsiModifier.STATIC)
                val name = freshMethodName(cls)
                val methodIndent = lineIndent(text, method.textRange.startOffset)
                return@withParseLock Proposal(
                    name = name,
                    isStatic = isStatic,
                    returnType = exprType,
                    params = params,
                    isExpression = true,
                    bodyText = expr.text.trim(),
                    replaceStart = s,
                    replaceLength = e - s,
                    insertOffset = method.textRange.endOffset,
                    methodIndent = methodIndent,
                    stmtIndent = methodIndent,
                )
            }

            val stmts = selectedStatements(file, s, e) ?: return@withParseLock null
            val firstStmt = stmts.first()
            val lastStmt = stmts.last()
            val block = firstStmt.parent as? PsiCodeBlock ?: return@withParseLock null
            val method = PsiTreeUtil.getParentOfType(block, PsiMethod::class.java, false) ?: return@withParseLock null
            val cls = method.containingClass ?: return@withParseLock null
            if (hasDisallowedControlFlowOrEscapingLocal(stmts, block, lastStmt.textRange.endOffset)) {
                return@withParseLock null
            }
            val params = collectCapturedLocals(stmts, firstStmt.textRange.startOffset, method) ?: return@withParseLock null
            val isStatic = method.hasModifierProperty(PsiModifier.STATIC)
            val name = freshMethodName(cls)
            val methodIndent = lineIndent(text, method.textRange.startOffset)
            val stmtIndent = lineIndent(text, firstStmt.textRange.startOffset)
            val rawBody = text.substring(firstStmt.textRange.startOffset, lastStmt.textRange.endOffset)
            Proposal(
                name = name,
                isStatic = isStatic,
                returnType = "void",
                params = params,
                isExpression = false,
                bodyText = rawBody,
                replaceStart = firstStmt.textRange.startOffset,
                replaceLength = lastStmt.textRange.endOffset - firstStmt.textRange.startOffset,
                insertOffset = method.textRange.endOffset,
                methodIndent = methodIndent,
                stmtIndent = stmtIndent,
            )
        } ?: return emptyList()

        return listOf(object : QuickFix {
            override val title = "Extract method '${proposal.name}'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val argList = proposal.params.joinToString(", ") { it.second }
                val paramDecl = proposal.params.joinToString(", ") { "${it.first} ${it.second}" }
                val mod = if (proposal.isStatic) "private static" else "private"
                val callText = if (proposal.isExpression) {
                    "${proposal.name}($argList)"
                } else {
                    "${proposal.name}($argList);"
                }
                val bodyIndent = "${proposal.methodIndent}    "
                val helperBody = if (proposal.isExpression) {
                    "${bodyIndent}return ${proposal.bodyText};"
                } else {
                    proposal.bodyText.lines().joinToString("\n") { line ->
                        val stripped = if (line.startsWith(proposal.stmtIndent)) line.removePrefix(proposal.stmtIndent) else line.trimStart()
                        if (stripped.isEmpty()) "" else "$bodyIndent$stripped"
                    }
                }
                val helper = buildString {
                    append("\n\n")
                    append("${proposal.methodIndent}$mod ${proposal.returnType} ${proposal.name}($paramDecl) {\n")
                    append(helperBody).append('\n')
                    append("${proposal.methodIndent}}")
                }
                return WorkspaceEdit.of(
                    ctx2.target.file,
                    DocumentEdit(proposal.replaceStart, proposal.replaceLength, callText),
                    DocumentEdit(proposal.insertOffset, 0, helper),
                )
            }
        })
    }

    private class Proposal(
        val name: String,
        val isStatic: Boolean,
        val returnType: String,
        val params: List<Pair<String, String>>,
        val isExpression: Boolean,
        val bodyText: String,
        val replaceStart: Int,
        val replaceLength: Int,
        val insertOffset: Int,
        val methodIndent: String,
        val stmtIndent: String,
    )

    private fun exactExpression(file: com.intellij.psi.PsiFile, s: Int, e: Int): PsiExpression? {
        var cur: PsiElement? = file.findElementAt(s) ?: return null
        while (cur != null) {
            if (cur is PsiExpression && cur.textRange.startOffset == s && cur.textRange.endOffset == e) {
                return cur
            }
            if (cur.textRange.startOffset < s || cur.textRange.endOffset > e) break
            cur = cur.parent
        }
        return null
    }

    private fun selectedStatements(file: com.intellij.psi.PsiFile, s: Int, e: Int): List<PsiStatement>? {
        val startEl = file.findElementAt(s) ?: return null
        val first = PsiTreeUtil.getParentOfType(startEl, PsiStatement::class.java, false) ?: return null
        val block = first.parent as? PsiCodeBlock ?: return null
        val picked = block.statements.filter { st ->
            st.textRange.endOffset > s && st.textRange.startOffset < e
        }
        if (picked.isEmpty()) return null
        if (picked.first().textRange.startOffset < s || picked.last().textRange.endOffset > e) return null
        return picked
    }

    private fun hasDisallowedControlFlowOrEscapingLocal(
        stmts: List<PsiStatement>,
        block: PsiCodeBlock,
        afterOffset: Int,
    ): Boolean {
        val declaredLocals = HashSet<PsiLocalVariable>()
        var bad = false
        for (st in stmts) {
            st.accept(object : PsiRecursiveElementVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (bad) return
                    if (element is PsiReturnStatement || element is PsiBreakStatement || element is PsiContinueStatement) {
                        bad = true
                        return
                    }
                    if (element is PsiLocalVariable) declaredLocals += element
                    super.visitElement(element)
                }
            })
            if (bad) return true
        }
        if (declaredLocals.isEmpty()) return false
        for (later in block.statements) {
            if (later.textRange.startOffset < afterOffset) continue
            later.accept(object : PsiRecursiveElementVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (bad) return
                    if (element is PsiReferenceExpression) {
                        val resolved = runCatching { element.resolve() }.getOrNull()
                        if (resolved is PsiLocalVariable && resolved in declaredLocals) {
                            bad = true
                            return
                        }
                    }
                    super.visitElement(element)
                }
            })
            if (bad) return true
        }
        return false
    }

    private fun collectCapturedLocals(
        roots: List<PsiElement>,
        selectionStart: Int,
        method: PsiMethod,
    ): List<Pair<String, String>>? {
        val captured = LinkedHashMap<String, String>() // name -> type
        var abort = false
        for (root in roots) {
            root.accept(object : PsiRecursiveElementVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (abort) return
                    if (element is PsiReferenceExpression) {
                        val resolved = runCatching { element.resolve() }.getOrNull()
                        when (resolved) {
                            is PsiLocalVariable -> {
                                if (resolved.textRange.startOffset < selectionStart &&
                                    PsiTreeUtil.isAncestor(method, resolved, true)
                                ) {
                                    if (isWritten(element)) {
                                        abort = true
                                        return
                                    }
                                    val type = resolved.type.presentableText.trim()
                                    if (type.isNotEmpty()) captured.putIfAbsent(resolved.name, type)
                                }
                            }
                            is PsiParameter -> {
                                if (PsiTreeUtil.isAncestor(method, resolved, true)) {
                                    if (isWritten(element)) {
                                        abort = true
                                        return
                                    }
                                    val type = resolved.type.presentableText.trim()
                                    if (type.isNotEmpty()) captured.putIfAbsent(resolved.name, type)
                                }
                            }
                        }
                    }
                    super.visitElement(element)
                }
            })
            if (abort) return null
        }
        return captured.entries.map { it.value to it.key }
    }

    private fun isWritten(ref: PsiReferenceExpression): Boolean {
        val p = ref.parent
        if (p is PsiAssignmentExpression && p.lExpression == ref) return true
        if (p is PsiUnaryExpression && p.operationSign.text in setOf("++", "--")) return true
        return false
    }

    private fun freshMethodName(cls: PsiClass): String {
        val existing = cls.methods.mapTo(HashSet()) { it.name }
        if ("extracted" !in existing) return "extracted"
        var i = 2
        while ("extracted$i" in existing) i++
        return "extracted$i"
    }
}

/**
 * Inline an unreassigned Java local variable declared with an initializer in the same block.
 */
internal class JavaInlineVariableActionProvider : ActionProvider {
    override val languages = JAVA_WAVE1_LANG

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val proposal = IntellijPsiHost.withParseLock {
            val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
            val text = file.text
            if (text.isEmpty()) return@withParseLock null
            val el = file.findElementAt(ctx.range.start.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
                ?: return@withParseLock null
            val variable = findTargetLocal(el) ?: return@withParseLock null
            val declStmt = variable.parent as? PsiDeclarationStatement ?: return@withParseLock null
            if (declStmt.declaredElements.size != 1) return@withParseLock null
            val block = declStmt.parent as? PsiCodeBlock ?: return@withParseLock null
            val init = variable.initializer ?: return@withParseLock null
            val initText = init.text.trim()
            if (initText.isEmpty()) return@withParseLock null
            val needsParens = needsParentheses(init)

            val usages = ArrayList<Pair<Int, Int>>() // start to length
            var mutated = false
            block.accept(object : PsiRecursiveElementVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (mutated) return
                    if (element is PsiReferenceExpression &&
                        element.textRange.startOffset >= declStmt.textRange.endOffset &&
                        element.referenceName == variable.name
                    ) {
                        val resolved = runCatching { element.resolve() }.getOrNull()
                        if (resolved == variable) {
                            val parent = element.parent
                            if ((parent is PsiAssignmentExpression && parent.lExpression == element) ||
                                (parent is PsiUnaryExpression && parent.operationSign.text in setOf("++", "--"))
                            ) {
                                mutated = true
                                return
                            }
                            val wrap = needsParens && parentNeedsParens(element)
                            usages += Triple(element.textRange.startOffset, element.textRange.length, wrap).let {
                                // Store sign via encoding below
                                (it.first to if (it.third) -it.second else it.second)
                            }
                        }
                    }
                    super.visitElement(element)
                }
            })
            if (mutated || usages.isEmpty()) return@withParseLock null

            val (from, to) = removableDeclSpan(declStmt.textRange.startOffset, declStmt.textRange.endOffset, text)
            Proposal(
                name = variable.name,
                initText = initText,
                declFrom = from,
                declLen = to - from,
                usages = usages,
            )
        } ?: return emptyList()

        return listOf(object : QuickFix {
            override val title = "Inline variable '${proposal.name}'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val edits = ArrayList<DocumentEdit>(proposal.usages.size + 1)
                for ((start, signedLen) in proposal.usages) {
                    val wrap = signedLen < 0
                    val len = if (wrap) -signedLen else signedLen
                    val replacement = if (wrap) "(${proposal.initText})" else proposal.initText
                    edits += DocumentEdit(start, len, replacement)
                }
                edits += DocumentEdit(proposal.declFrom, proposal.declLen, "")
                return WorkspaceEdit.of(ctx2.target.file, *edits.toTypedArray())
            }
        })
    }

    private class Proposal(
        val name: String,
        val initText: String,
        val declFrom: Int,
        val declLen: Int,
        val usages: List<Pair<Int, Int>>,
    )

    private fun findTargetLocal(el: PsiElement): PsiLocalVariable? {
        val local = PsiTreeUtil.getParentOfType(el, PsiLocalVariable::class.java, false)
        if (local != null) {
            val id = local.nameIdentifier
            if (id != null && el.textRange.startOffset in id.textRange.startOffset..id.textRange.endOffset) {
                return local
            }
        }
        val ref = PsiTreeUtil.getParentOfType(el, PsiReferenceExpression::class.java, false) ?: return null
        if (ref.qualifierExpression != null) return null
        return runCatching { ref.resolve() }.getOrNull() as? PsiLocalVariable
    }

    private fun needsParentheses(init: PsiExpression): Boolean =
        init is PsiBinaryExpression ||
            init is PsiPolyadicExpression ||
            init is PsiConditionalExpression ||
            init is PsiTypeCastExpression ||
            init is PsiAssignmentExpression

    private fun parentNeedsParens(ref: PsiReferenceExpression): Boolean {
        val p = ref.parent
        return p is PsiBinaryExpression ||
            p is PsiPolyadicExpression ||
            p is PsiPrefixExpression ||
            p is PsiPostfixExpression ||
            p is PsiTypeCastExpression ||
            (p is PsiReferenceExpression && p.qualifierExpression == ref)
    }
}

private fun lineIndent(text: String, offset: Int): String {
    val lineStart = if (offset <= 0) 0 else text.lastIndexOf('\n', offset - 1) + 1
    var end = lineStart
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
    return text.substring(lineStart, end)
}

private fun removableDeclSpan(start: Int, end: Int, text: String): Pair<Int, Int> {
    var lineStart = if (start <= 0) 0 else text.lastIndexOf('\n', start - 1) + 1
    var lineEnd = text.indexOf('\n', end).let { if (it < 0) text.length else it }
    if (!text.substring(lineStart, start).isBlank() || !text.substring(end, lineEnd).isBlank()) {
        return start to end
    }
    val to = if (lineEnd < text.length) lineEnd + 1 else lineEnd
    if (lineStart > 0 && to == text.length && text[lineStart - 1] == '\n') lineStart--
    return lineStart to to
}

private val JAVA_KEYWORDS = setOf(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
    "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
    "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
    "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
    "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
    "volatile", "while", "var", "record", "sealed", "permits",
)
