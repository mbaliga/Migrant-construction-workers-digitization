package org.bocw.platform.analytics

import net.sf.jsqlparser.JSQLParserException
import net.sf.jsqlparser.expression.Function
import net.sf.jsqlparser.expression.Expression
import net.sf.jsqlparser.expression.CaseExpression
import net.sf.jsqlparser.expression.operators.arithmetic.Division
import net.sf.jsqlparser.expression.operators.arithmetic.IntegerDivision
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo
import net.sf.jsqlparser.parser.CCJSqlParserUtil
import net.sf.jsqlparser.schema.Column
import net.sf.jsqlparser.schema.Table
import net.sf.jsqlparser.statement.select.AllColumns
import net.sf.jsqlparser.statement.select.AllTableColumns
import net.sf.jsqlparser.statement.select.ParenthesedSelect
import net.sf.jsqlparser.statement.select.PlainSelect
import net.sf.jsqlparser.statement.select.Select
import net.sf.jsqlparser.statement.select.SetOperationList
import net.sf.jsqlparser.statement.select.WithItem
import net.sf.jsqlparser.util.TablesNamesFinder

/** The SQL was refused. [rule] is a stable machine code, [message] is safe to show (never echoes literals). */
class SqlRejected(val rule: String, message: String) : RuntimeException(message)

/** What the guard learned about an accepted query; the suppressor and the permission check work from it. */
data class GuardResult(
    /** Catalog relations the query reads (unqualified or `analytics.`-qualified). */
    val relations: Set<String>,
    /** Output label (lower case) -> semantics it carries, through aliases and expressions (taint analysis). */
    val labelSemantics: Map<String, Set<Semantic>>,
    val usesNegativeFilter: Boolean,
)

/**
 * Validates SQL for `POST /v1/admin/ask` in three independent layers (the database role and READ ONLY transaction are the fourth):
 *
 *  1. A lexer that sees the raw text: one statement only, no `;`, no comments, no dollar quoting, no escape/unicode string
 *     prefixes, no non-ASCII outside string literals, no quoted identifiers except plain lower-case names, operators from a fixed set.
 *  2. A deny-list of keywords, `pg_*` / `lo_*` / `dblink*` / system-catalog names and an allow-list of functions and cast types, on tokens.
 *  3. A JSqlParser AST check: the statement is a plain SELECT (optionally with WITH ... SELECT), every table is an `analytics` relation
 *     of the semantic catalog or a CTE of the query, and a taint analysis (see [Taint]) over select aliases decides which output
 *     columns are counts or measures; filters on those are refused, identifying columns are refused.
 *
 * Anything this guard cannot positively understand is rejected: it is a conservative filter, not a SQL dialect checker.
 */
object SqlGuard {
    const val SCHEMA = "analytics"

    // ------------------------------------------------------------------ layer 1: lexer

    private enum class T { WORD, STRING, NUMBER, OP, LPAREN, RPAREN, COMMA, DOT, CAST }

    private data class Tok(val type: T, val text: String, val adjacentToPrev: Boolean, val quoted: Boolean = false)

    private val ALLOWED_OPS = setOf("+", "-", "*", "/", "%", "=", "<", ">", "<=", ">=", "<>", "!=", "||")
    private const val OP_CHARS = "+-*/<>=~!@#%^&|?"
    private const val MAX_TOKENS = 1500
    private const val MAX_DEPTH = 12
    private val SIMPLE_IDENT = Regex("[a-z_][a-z0-9_]*")

    private fun reject(rule: String, message: String): Nothing = throw SqlRejected(rule, message)

    private fun lex(sql: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        var lastEnd = -1
        fun add(type: T, text: String, start: Int, end: Int, quoted: Boolean = false) {
            out += Tok(type, text, adjacentToPrev = out.isNotEmpty() && lastEnd == start, quoted = quoted)
            lastEnd = end
            if (out.size > MAX_TOKENS) reject("too_long", "The query is too large.")
        }
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> i++
                c.code < 0x20 || c.code == 0x7f -> reject("control_character", "Control characters are not allowed.")
                c.code > 0x7e -> reject("non_ascii", "Non-ASCII characters are only allowed inside string literals.")
                c == ';' -> reject("semicolon", "Only one statement is allowed; remove the semicolon.")
                c == '\\' || c == '`' || c == '$' || c == '[' || c == ']' || c == '{' || c == '}' || c == '@' || c == '#' || c == '?' ->
                    reject("character", "The character '$c' is not allowed.")
                c == '-' && sql.startsWith("--", i) -> reject("comment", "Comments are not allowed.")
                c == '/' && sql.startsWith("/*", i) -> reject("comment", "Comments are not allowed.")
                c == '\'' -> {
                    val prev = out.lastOrNull()
                    if (prev != null && lastEnd == i && (prev.type == T.WORD && prev.text.length <= 2 && prev.text in setOf("e", "b", "x", "n", "u") || prev.type == T.OP && prev.text == "&")) {
                        reject("string_prefix", "Escape, bit, hex and unicode string prefixes are not allowed.")
                    }
                    val start = i
                    i++
                    val sb = StringBuilder()
                    var closed = false
                    while (i < sql.length) {
                        if (sql[i] == '\'') {
                            if (i + 1 < sql.length && sql[i + 1] == '\'') { sb.append('\''); i += 2; continue }
                            closed = true; i++; break
                        }
                        if (sql[i].code < 0x20 && sql[i] != '\n' && sql[i] != '\t') reject("control_character", "Control characters are not allowed.")
                        sb.append(sql[i]); i++
                    }
                    if (!closed) reject("unterminated_string", "Unterminated string literal.")
                    add(T.STRING, sb.toString(), start, i)
                }
                c == '"' -> {
                    val start = i
                    i++
                    val sb = StringBuilder()
                    var closed = false
                    while (i < sql.length) {
                        if (sql[i] == '"') { closed = true; i++; break }
                        sb.append(sql[i]); i++
                    }
                    if (!closed) reject("unterminated_identifier", "Unterminated quoted identifier.")
                    val name = sb.toString()
                    if (!SIMPLE_IDENT.matches(name)) reject("quoted_identifier", "Quoted identifiers must be plain lower-case names (a-z, 0-9, _); write them without quotes.")
                    add(T.WORD, name, start, i, quoted = true)
                }
                c.isDigit() -> {
                    val start = i
                    while (i < sql.length && (sql[i].isDigit() || sql[i] == '.')) i++
                    if (i < sql.length && (sql[i] == 'e' || sql[i] == 'E') && i + 1 < sql.length && (sql[i + 1].isDigit() || ((sql[i + 1] == '+' || sql[i + 1] == '-') && i + 2 < sql.length && sql[i + 2].isDigit()))) {
                        i += 2
                        while (i < sql.length && sql[i].isDigit()) i++
                    }
                    if (i < sql.length && (sql[i].isLetter() || sql[i] == '_')) reject("number", "Malformed number.")
                    add(T.NUMBER, sql.substring(start, i), start, i)
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) {
                        if (sql[i].code > 0x7e) reject("non_ascii", "Non-ASCII characters are only allowed inside string literals.")
                        i++
                    }
                    add(T.WORD, sql.substring(start, i).lowercase(), start, i)
                }
                c == '(' -> { add(T.LPAREN, "(", i, i + 1); i++ }
                c == ')' -> { add(T.RPAREN, ")", i, i + 1); i++ }
                c == ',' -> { add(T.COMMA, ",", i, i + 1); i++ }
                c == '.' -> { add(T.DOT, ".", i, i + 1); i++ }
                c == ':' -> {
                    if (sql.startsWith("::", i)) { add(T.CAST, "::", i, i + 2); i += 2 } else reject("character", "The character ':' is only allowed as '::'.")
                }
                c in OP_CHARS -> {
                    val start = i
                    while (i < sql.length && sql[i] in OP_CHARS) i++
                    val op = sql.substring(start, i)
                    if (op !in ALLOWED_OPS) reject("operator", "The operator '$op' is not allowed. Allowed: + - * / % = < > <= >= <> != ||")
                    add(T.OP, op, start, i)
                }
                else -> reject("character", "Unsupported character.")
            }
        }
        return out
    }

    // ------------------------------------------------------------------ layer 2: deny-list and allow-lists on tokens

    /** Words that must not appear anywhere (as keyword, identifier or alias): statements, session control, catalogs, identity. */
    private val DENIED_WORDS = setOf(
        "insert", "update", "delete", "merge", "upsert", "drop", "alter", "create", "truncate", "grant", "revoke", "copy", "do", "set", "reset", "show",
        "execute", "prepare", "deallocate", "call", "vacuum", "analyze", "analyse", "explain", "listen", "notify", "unlisten", "lock", "refresh",
        "declare", "fetch", "move", "discard", "load", "comment", "into", "returning", "begin", "commit", "rollback", "abort", "savepoint", "release",
        "start", "cluster", "reindex", "checkpoint", "security", "owner", "session", "role", "authorization", "recursive", "table", "tablesample",
        "user", "current_user", "session_user", "current_role", "current_catalog", "current_schema", "current_schemas", "current_database",
        "information_schema", "set_config", "current_setting", "version", "xmlparse", "xmlelement", "xmlforest",
        "regclass", "regproc", "regprocedure", "regoper", "regoperator", "regtype", "regnamespace", "regrole", "regconfig", "regdictionary", "regcollation",
        "oid", "xid", "xid8", "cid", "tid",
    )

    private fun deniedWord(w: String): Boolean =
        w in DENIED_WORDS || w.startsWith("pg_") || w.startsWith("lo_") || w.contains("dblink") || w.startsWith("information_schema") || w.startsWith("bocw")

    /** Schemas by name: any schema other than analytics is refused when it qualifies a relation (checked on the AST); these words are also refused as qualifiers. */
    private val DENIED_QUALIFIERS = setOf("public", "app", "pg_catalog", "information_schema")

    /** Words that may be followed by `(` without being a function call. */
    private val SYNTAX_BEFORE_PAREN = setOf(
        "in", "from", "join", "on", "as", "using", "values", "and", "or", "not", "where", "having", "select", "when", "then", "else", "case", "exists",
        "any", "all", "some", "by", "over", "filter", "within", "group", "union", "intersect", "except", "limit", "offset", "between", "like", "ilike",
        "similar", "is", "lateral", "distinct", "partition", "order", "rows", "range", "with", "cross", "inner", "left", "right", "full", "natural",
        "outer", "end", "asc", "desc", "nulls", "to", "escape", "at", "interval", "unbounded", "preceding", "following", "current", "row", "only",
    ) - setOf("left", "right") // left(text, n) and right(text, n) are functions; the join keywords are never followed by '(' in valid SQL

    /** Functions (and function-like syntax and cast type names) that may be called. Everything else is refused. */
    val ALLOWED_FUNCTIONS = setOf(
        // aggregates
        "count", "sum", "avg", "min", "max", "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop", "bool_and", "bool_or", "every",
        "percentile_cont", "percentile_disc", "mode",
        // windows
        "row_number", "rank", "dense_rank", "percent_rank", "cume_dist", "ntile", "lag", "lead", "first_value", "last_value", "nth_value",
        // numeric
        "abs", "ceil", "ceiling", "floor", "round", "trunc", "sqrt", "power", "mod", "sign", "ln", "log", "exp", "greatest", "least",
        // null handling and syntax with parentheses
        "coalesce", "nullif", "cast", "extract", "substring", "trim", "position",
        // text
        "lower", "upper", "length", "char_length", "btrim", "ltrim", "rtrim", "replace", "left", "right", "initcap", "concat", "concat_ws", "substr", "split_part",
        // time
        "date_trunc", "date_part", "age", "now", "to_char",
        // sets
        "generate_series",
        // type names that take (precision)
        "numeric", "decimal", "varchar", "char", "character", "timestamp", "timestamptz", "time", "interval", "float",
    )

    private val CAST_TYPES = setOf(
        "int", "integer", "int2", "int4", "int8", "smallint", "bigint", "numeric", "decimal", "real", "float", "float4", "float8", "double", "precision",
        "text", "varchar", "char", "character", "varying", "date", "timestamp", "timestamptz", "time", "interval", "boolean", "bool", "with", "without", "zone",
    )

    private fun tokenChecks(tokens: List<Tok>) {
        var depth = 0
        var maxDepth = 0
        for ((i, t) in tokens.withIndex()) {
            val prev = tokens.getOrNull(i - 1)
            val next = tokens.getOrNull(i + 1)
            when (t.type) {
                T.LPAREN -> { depth++; maxDepth = maxOf(maxDepth, depth) }
                T.RPAREN -> { depth--; if (depth < 0) reject("parenthesis", "Unbalanced parentheses.") }
                T.WORD -> {
                    if (deniedWord(t.text)) reject("denied_word", "'${t.text}' is not allowed in analytics queries.")
                    if (t.text in DENIED_QUALIFIERS && (next?.type == T.DOT || prev?.type == T.DOT)) reject("schema", "Only the analytics schema may be referenced.")
                    if (t.text == "for" && next?.type == T.WORD && next.text in setOf("share", "no", "key", "update")) reject("locking", "Row locking clauses are not allowed.")
                    if (next?.type == T.LPAREN && t.text !in SYNTAX_BEFORE_PAREN && prev?.type != T.DOT) {
                        if (t.text !in ALLOWED_FUNCTIONS) reject("function", "Function '${t.text}' is not allowed. Allowed functions: ${ALLOWED_FUNCTIONS.filter { it.length > 1 }.sorted().joinToString(", ")}.")
                    } else if (next?.type == T.LPAREN && prev?.type == T.DOT) {
                        reject("function", "Schema-qualified function calls are not allowed.")
                    }
                    if (prev?.type == T.CAST && t.text !in CAST_TYPES) reject("cast_type", "Casting to '${t.text}' is not allowed.")
                }
                else -> Unit
            }
        }
        if (depth != 0) reject("parenthesis", "Unbalanced parentheses.")
        if (maxDepth > MAX_DEPTH) reject("too_deep", "The query is nested too deeply.")
        // the AST layer sees SELECT/WITH; this catches anything else that starts the statement (VALUES, TABLE, ...)
        val first = tokens.firstOrNull() ?: reject("empty", "The query is empty.")
        if (first.type == T.LPAREN) return
        if (first.type != T.WORD || first.text !in setOf("select", "with")) reject("not_select", "Only SELECT queries (optionally with WITH) are allowed.")
    }

    // ------------------------------------------------------------------ layer 3: AST

    /** Collects column names used in one expression (descending into sub-selects: deliberately over-inclusive). */
    private class ColumnNames : TablesNamesFinder<Any?>() {
        val names = LinkedHashSet<String>()
        init { init(true) }
        override fun <S> visit(column: Column, context: S): Any? { names += column.columnName.lowercase().trim('"'); return null }
    }

    private fun columnNames(e: Expression?): Set<String> {
        if (e == null) return emptySet()
        val f = ColumnNames()
        e.accept(f as net.sf.jsqlparser.expression.ExpressionVisitor<Any?>, null)
        return f.names
    }

    /**
     * Columns used inside an expression that can branch on a value or fail depending on it: CASE, a division or modulo whose divisor is
     * not provably non-zero (`nullif(x, 0)` or a non-zero literal) and any function other than plain aggregation/rounding/null handling.
     * Applied to the select list, GROUP BY and ORDER BY. Suppression masks output cells only, so without this a count could be probed
     * through an error (`CASE WHEN n = 3 THEN 1/0 END`) that is visible even when the cell is not.
     */
    private class RiskyColumns : TablesNamesFinder<Any?>() {
        val names = LinkedHashSet<String>()
        init { init(true) }
        private fun take(e: Expression) { names += columnNames(e) }

        private fun safeDivisor(d: Expression?): Boolean = when (d) {
            is net.sf.jsqlparser.expression.LongValue -> d.value != 0L
            is net.sf.jsqlparser.expression.DoubleValue -> d.value != 0.0
            is Function -> d.name.lowercase() == "nullif" && (d.parameters?.size == 2) &&
                (d.parameters[1] as? net.sf.jsqlparser.expression.LongValue)?.value == 0L
            is net.sf.jsqlparser.expression.Parenthesis -> safeDivisor(d.expression)
            else -> false
        }

        override fun <S> visit(e: CaseExpression, context: S): Any? { take(e); return super.visit(e, context) }
        override fun <S> visit(e: Division, context: S): Any? { if (!safeDivisor(e.rightExpression)) take(e); return super.visit(e, context) }
        override fun <S> visit(e: IntegerDivision, context: S): Any? { if (!safeDivisor(e.rightExpression)) take(e); return super.visit(e, context) }
        override fun <S> visit(e: Modulo, context: S): Any? { if (!safeDivisor(e.rightExpression)) take(e); return super.visit(e, context) }
        override fun <S> visit(function: Function, context: S): Any? {
            val n = function.name.lowercase()
            if (n !in PURE_FUNCTIONS && n !in AGGREGATES && n !in NULL_SAFE) take(function)
            return super.visit(function, context)
        }
        override fun <S> visit(column: Column, context: S): Any? = null
    }

    private val NULL_SAFE = setOf("nullif", "greatest", "least")
    private val AGGREGATES = setOf("count", "sum", "avg", "min", "max")

    private fun riskyColumns(e: Expression?, into: MutableSet<String>) {
        if (e == null) return
        val f = RiskyColumns()
        e.accept(f as net.sf.jsqlparser.expression.ExpressionVisitor<Any?>, null)
        into += f.names
    }

    /** Default output label of an unaliased select item, as Postgres names it. */
    private fun defaultLabel(e: Expression): String = when (e) {
        is Column -> e.columnName.lowercase().trim('"')
        is Function -> e.name.lowercase()
        is net.sf.jsqlparser.expression.CastExpression -> defaultLabel(e.leftExpression)
        else -> "?column?"
    }

    /**
     * [derived]: the item is not a plain column or a plain aggregate/rounding of one (it multiplies, divides, adds, compares ...): a number
     * computed from a small count would no longer be recognisable as one (7 * 2 = 14), so it is treated as a MEASURE of the group
     * instead of a COUNT: masked together with the group's real counts, which must then be selected too.
     */
    private class Item(val label: String, val sources: Set<String>, val derived: Boolean)

    private val PURE_FUNCTIONS = setOf("sum", "min", "max", "avg", "round", "floor", "ceil", "ceiling", "trunc", "abs", "coalesce")

    private fun isPure(e: Expression?): Boolean = when (e) {
        null -> true
        is Column -> true
        is net.sf.jsqlparser.expression.LongValue, is net.sf.jsqlparser.expression.DoubleValue, is net.sf.jsqlparser.expression.NullValue -> true
        is net.sf.jsqlparser.expression.CastExpression -> isPure(e.leftExpression)
        is Function -> e.name.lowercase() in PURE_FUNCTIONS && !e.isDistinct && (e.parameters?.all { isPure(it) } ?: true)
        else -> false
    }

    /** Walks the whole statement collecting tables, CTE names, functions, select items and the columns used in row filters. */
    private class Walker : TablesNamesFinder<Any?>() {
        val tables = ArrayList<Table>()
        val cteNames = HashSet<String>()
        val functions = ArrayList<String>()
        val items = ArrayList<Item>()
        val filterColumns = LinkedHashSet<String>()
        val riskyColumns = LinkedHashSet<String>()
        var unsupported: String? = null
        var unsupportedSchema = false
        init { init(true) }

        override fun <S> visit(table: Table, context: S): Any? { tables += table; return super.visit(table, context) }

        /** A column's qualifier (alias or table name) is not a FROM item: do not treat it as a table reference. Other schemas stay refused. */
        override fun <S> visit(column: Column, context: S): Any? {
            val q = column.table
            if (q?.schemaName != null && q.schemaName.lowercase().trim('"') != SCHEMA) unsupportedSchema = true
            return null
        }

        override fun <S> visit(function: Function, context: S): Any? { functions += function.name.lowercase(); return super.visit(function, context) }

        override fun <S> visit(withItem: WithItem<*>, context: S): Any? {
            withItem.alias?.name?.let { cteNames += it.lowercase().trim('"') }
            if (withItem.parenthesedStatement !is Select) unsupported = "A WITH item must be a SELECT."
            return super.visit(withItem, context)
        }

        override fun <S> visit(plain: PlainSelect, context: S): Any? {
            if (plain.intoTables != null || plain.intoTempTable != null) unsupported = "SELECT INTO is not allowed."
            if (plain.forUpdateTable != null || plain.forMode != null) unsupported = "Row locking clauses are not allowed."
            plain.selectItems.forEach { si ->
                val e = si.expression
                if (e is AllColumns || e is AllTableColumns) return@forEach
                val label = si.alias?.name?.lowercase()?.trim('"') ?: defaultLabel(e)
                items += Item(label, columnNames(e), derived = !isPure(e))
                riskyColumns(e, riskyColumns)
            }
            plain.groupBy?.groupByExpressionList?.forEach { riskyColumns(it as? Expression, riskyColumns) }
            plain.orderByElements?.forEach { riskyColumns(it.expression, riskyColumns) }
            filterColumns += columnNames(plain.where)
            filterColumns += columnNames(plain.having)
            plain.joins?.forEach { j ->
                j.onExpressions?.forEach { filterColumns += columnNames(it) }
                j.usingColumns?.forEach { filterColumns += it.columnName.lowercase() }
            }
            return super.visit(plain, context)
        }
    }

    /**
     * Taint analysis. Every catalog column name carries its semantics; a select alias inherits the union of the semantics of the
     * columns used in its expression (repeated until stable, so aliases of aliases, CTEs and sub-selects are followed).
     */
    private fun taint(catalog: SemanticSnapshot, used: Set<String>, items: List<Item>): Map<String, Set<Semantic>> {
        // seeded from the relations this query reads only: the same column name can mean different things in different views
        val map = HashMap<String, MutableSet<Semantic>>()
        used.mapNotNull { catalog.relations[it] }.forEach { r -> r.columns.forEach { c -> map.getOrPut(c.name) { mutableSetOf() }.add(c.semantic) } }
        var changed = true
        var rounds = 0
        while (changed && rounds++ < 50) {
            changed = false
            for (it in items) {
                val inherited = it.sources.flatMap { s -> map[s].orEmpty() }.filter { s -> s != Semantic.DIMENSION }
                    .map { s -> if (it.derived && s == Semantic.COUNT) Semantic.MEASURE else s }.toSet()
                if (inherited.isNotEmpty()) {
                    val target = map.getOrPut(it.label) { mutableSetOf() }
                    if (target.addAll(inherited)) changed = true
                }
            }
        }
        return map
    }

    fun check(rawSql: String, catalog: SemanticSnapshot, maxLength: Int = 4000): GuardResult {
        val sql = rawSql.trim()
        if (sql.isEmpty()) reject("empty", "The query is empty.")
        if (sql.length > maxLength) reject("too_long", "The query is longer than $maxLength characters.")
        val tokens = lex(sql)
        tokenChecks(tokens)

        val statement = try {
            CCJSqlParserUtil.parse(sql)
        } catch (e: JSQLParserException) {
            reject("syntax", "The query could not be parsed as a plain SELECT.")
        } catch (e: RuntimeException) {
            reject("syntax", "The query could not be parsed as a plain SELECT.")
        } catch (e: StackOverflowError) {
            reject("too_deep", "The query is nested too deeply.")
        }
        if (statement !is Select || !(statement is PlainSelect || statement is SetOperationList || statement is ParenthesedSelect)) {
            reject("not_select", "Only SELECT queries (optionally with WITH) are allowed.")
        }
        val walker = Walker()
        try {
            (statement as Select).accept(walker as net.sf.jsqlparser.statement.select.SelectVisitor<Any?>, null)
        } catch (e: RuntimeException) {
            reject("syntax", "The query could not be analysed.")
        } catch (e: StackOverflowError) {
            reject("too_deep", "The query is nested too deeply.")
        }
        walker.unsupported?.let { reject("not_select", it) }
        if (walker.unsupportedSchema) reject("schema", "Only the analytics schema may be referenced.")

        val used = LinkedHashSet<String>()
        for (t in walker.tables) {
            val name = t.name.lowercase().trim('"')
            val schema = t.schemaName?.lowercase()?.trim('"')
            if (t.databaseName != null) reject("schema", "Database-qualified names are not allowed.")
            if (schema != null) {
                if (schema != SqlGuard.SCHEMA) reject("schema", "Only the analytics schema may be referenced.")
                if (name !in catalog.relations) reject("unknown_relation", "analytics.$name does not exist. Call GET /v1/admin/analytics/catalog for the available views.")
                used += name
            } else if (name in walker.cteNames) {
                // a CTE of this query
            } else if (name in catalog.relations) {
                used += name
            } else {
                reject("unknown_relation", "'$name' is not an analytics relation or a CTE of this query. Call GET /v1/admin/analytics/catalog for the available views.")
            }
        }
        // functions seen by the AST must pass the same allow-list as on tokens (e.g. functions the lexer layer could not see as such)
        walker.functions.firstOrNull { it !in ALLOWED_FUNCTIONS }?.let { reject("function", "Function '$it' is not allowed.") }

        val tainted = taint(catalog, used, walker.items)
        if (walker.items.any { i -> i.sources.any { s -> Semantic.IDENTIFYING in tainted[s].orEmpty() } } ||
            tokens.any { it.type == T.WORD && Semantic.IDENTIFYING in catalog.semanticsByColumn[it.text].orEmpty() }
        ) {
            reject("identifying_column", "The query selects a column that identifies individuals, which analytics never returns.")
        }
        val filtered = walker.filterColumns.filter { n -> tainted[n].orEmpty().any { it == Semantic.COUNT || it == Semantic.MEASURE } }
        if (filtered.isNotEmpty()) {
            reject(
                "filter_on_count",
                "Rows may not be filtered, joined or grouped-filtered on count or measure columns (${filtered.sorted().joinToString(", ")}): " +
                    "this would reveal small groups. Select the counts and filter the result in your client instead.",
            )
        }
        val probed = walker.riskyColumns.filter { n -> tainted[n].orEmpty().any { it == Semantic.COUNT || it == Semantic.MEASURE } }
        if (probed.isNotEmpty()) {
            reject(
                "branch_on_count",
                "Count or measure columns (${probed.sorted().joinToString(", ")}) may not be used inside CASE, a division by anything but nullif(x, 0) or a constant, or computed functions: " +
                    "the outcome (or an error) would reveal small groups. Select the counts as they are and compute in your client.",
            )
        }
        val negative = tokens.any { (it.type == T.OP && (it.text == "<>" || it.text == "!=")) || (it.type == T.WORD && it.text == "not") }
        return GuardResult(used, tainted.mapValues { it.value.toSet() }, negative)
    }
}
