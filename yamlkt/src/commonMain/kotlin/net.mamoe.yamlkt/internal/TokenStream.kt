@file:JvmMultifileClass
@file:JvmName("YamlUtils")
@file:Suppress("NOTHING_TO_INLINE")

package net.mamoe.yamlkt.internal

import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.jvm.JvmField
import kotlin.jvm.JvmMultifileClass
import kotlin.jvm.JvmName

internal enum class Token(val value: Char) {
    COMMA(','),
    COLON(':'),

    MULTILINE_LIST_FLAG('-'),

    LIST_BEGIN('['),
    LIST_END(']'),

    MAP_BEGIN('{'),
    MAP_END('}'),

    //explicit-key
    EXPLICIT_MAPPING_KEY('?'),

    STRING(' '),
    STRING_NULL(' ');

    companion object {
        // char-TokenClass mapping
        @JvmField
        val values: Array<Token?> = createTokenValues()

        private const val valuesLastIndex: Char = 125.toChar()

        operator fun get(char: Char): Token? =
            if (char > valuesLastIndex) null else values[char.code]
    }
}

private fun createTokenValues(): Array<Token?> {
    val all = arrayOf(
        Token.COMMA,
        Token.COLON,
        Token.LIST_END, Token.LIST_BEGIN,
        Token.MAP_END, Token.MAP_BEGIN,
        Token.MULTILINE_LIST_FLAG
    )

    return arrayOfNulls<Token>(
        all.maxOf { it.value.code } + 1
    ).apply {
        for (tokenClass in all) {
            set(tokenClass.value.code, tokenClass)
        }
    }
}

internal inline val END_OF_FILE: Nothing? get() = null

/**
 * Resizable [CharArray], keep the size in a whole process.
 */
internal open class StringBufHolder {

    /**
     * Only for internal use
     */
    private var _stringBuf: CharArray = CharArray(32)

    @Suppress("PropertyName")
    protected var _stringLength: Int = 0

    private fun incStringBuf() {
        _stringBuf = _stringBuf.copyOf(_stringBuf.size + _stringBuf.size.ushr(1))
    }

    fun takeStringBuf(): String {
        return this._stringBuf.concatToString(0, 0 + _stringLength).also {
            _stringLength = 0
            // println(it)
        }
    }

    fun takeStringBufTrimEnd(): String {
        for (i in _stringLength - 1 downTo 0) {
            if (_stringBuf[i] != ' ') {
                _stringLength = 0
                return _stringBuf.concatToString(0, 0 + (i + 1))
            }
        }
        return ""
    }

    fun append(c: Char) {
        if (_stringLength == _stringBuf.size) incStringBuf()
        _stringBuf[_stringLength++] = c
    }

    fun append(source: String, startIndex: Int, endIndex: Int) {
        val length = endIndex - startIndex
        val requiredSize = _stringLength + length + 1
        while (_stringBuf.size < requiredSize) {
            incStringBuf()
        }
        for (i in 0..length) _stringBuf[_stringLength++] = source[startIndex + i]
    }
}

/**
 * The stream of [Token]s and [String]s
 *
 * ### Example
 * For input YAML string
 * ```yaml
 * list:
 *   - a
 *   - b
 * ```
 * This stream provides a sequence of values(whitespaces omitted):
 * `"list"`, [Token.COLON], [Token.MULTILINE_LIST_FLAG], `"a"`, [Token.MULTILINE_LIST_FLAG], `"b"`
 */
internal class TokenStream(
    @JvmField val source: String
) : StringBufHolder() {
    private var stateFlags: Int = 0

    @JvmField
    var cur: Int = 0

    /**
     * Syntactical indent
     */
    @JvmField
    var currentIndent: Int = 0

    /**
     * Explicit leading space
     */
    @JvmField
    var leadingSpace: Int = 0

    /**
     * The buffer for prepared [String] values
     */
    @JvmField
    var strBuff: String? = null

    /**
     * Whether the current string is quoted
     */
    var quoted: Boolean
        get() = hasAllFlags(FLAG_QUOTED)
        set(value) = setFlags(FLAG_QUOTED, value)

    /**
     * Whether the current string is decoded after a newline.
     */
    var newLined: Boolean
        get() = hasAllFlags(FLAG_NEW_LINED)
        set(value) = setFlags(FLAG_NEW_LINED, value)

    var isLatestFailedAsToken: Boolean
        get() = hasAllFlags(FLAG_LATEST_FAILED_AS_TOKEN)
        set(value) = setFlags(FLAG_LATEST_FAILED_AS_TOKEN, value)

    inline val endOfInput: Boolean get() = cur == source.length

    @JvmField
    var escapeCount = 0

    /**
     * Character index to skip during reading. Automatically resets to null after being ignored.
     */
    @JvmField
    var ignoreIndex: Int? = null


    fun subSourceTrimEnd(offset: Int, endIndex: Int): String {
        for (i in endIndex - 1 downTo offset) {
            if (source[i] != ' ') {
                return source.substring(offset, i + 1)
            }
        }
        return ""
    }

    // region escape buf
    fun flushEsc() {
        if (escapeCount == 0) {
            return
        }
        append(HexConverter.hexToLong(escapeBuff, 0, escapeCount).toInt().toChar())
        escapeCount = 0
    }

    /**
     * Used only in [readUnquotedString]
     */
    @JvmField
    val escapeBuff = CharArray(16)

    fun appendEsc(c: Char) {
        escapeBuff[escapeCount++] = c
        if (escapeCount == 4) {
            flushEsc()
        }
    }
    // endregion

    /**
     * Tokens that should be used one more time
     */
    private val reuseTokenStack: Stack<Any> = Stack()

    fun reuseToken(token: Token) {
        reuseTokenStack.add(token)
    }

    fun reuseToken(string: String) {
        reuseTokenStack.add(string)
    }


    /**
     * Attempts to pop the top element from [reuseTokenStack]. When the stack is empty,
     * calls [nextTokenWithoutStack] to read a token from the [source] string.
     *
     * Returns [END_OF_FILE] if end of file is reached.
     *
     * If [Token.STRING] is returned, [strBuff] will also be updated.
     *
     * ### Implementation Details
     *   First, it continuously consumes the stream (moving `cur` backward) until the first non-whitespace character is found.
     *   During this process, if [ignoreIndex] is set, it skips characters at [ignoreIndex] (resets to `null` after skipping) and increments [currentIndent].
     *
     *   Then it attempts to match this character to a valid [Token]. If no match is found, it is parsed as a string.
     *
     *   If the matched [Token] is one of [Token.COLON], [Token.COMMA], [Token.MULTILINE_LIST_FLAG], or [Token.EXPLICIT_MAPPING_KEY],
     *   **it requires the next character to also be whitespace**; **otherwise**, it is parsed as a string and the [isLatestFailedAsToken] flag is set.
     *
     * ### Warning
     *  If expecting a [Token] from the set [Token.COLON], [Token.COMMA], [Token.MULTILINE_LIST_FLAG], or [Token.EXPLICIT_MAPPING_KEY],
     *  **you must** check the stream state when [Token.STRING] is returned.
     *  When the character following these [Token] characters is not whitespace, the [isLatestFailedAsToken] flag is set and the remaining content is stored in [strBuff].
     */
    fun nextToken(stopOnComma: Boolean): Token? {
        isLatestFailedAsToken = false

        val reuse = reuseTokenStack.popOrNull()
        if (reuse != null) {
            return if (reuse is String) {
                // currentToken = Token.STRING
                strBuff = reuse
                Token.STRING
            } else {
                reuse as Token
            }
        }
        return nextTokenWithoutStack(stopOnComma)
    }


    /**
     * Always read a token or a string from [source]
     *
     * @see nextToken
     * */
    private fun nextTokenWithoutStack(stopOnComma: Boolean): Token? {
        newLined = false
        leadingSpace = 0
        //currentIndent = 0
        whileNotEOFIndexed { char, index ->
            fun withIncreaseIndent(result: Token): Token {
                currentIndent++
                return result
            }
            fun requireWhitespaceResult(result: Token): Token {
                if (source.getOrNull(index)?.isWhitespace() == true) {
                    return withIncreaseIndent(result)
                }
                isLatestFailedAsToken = true
                val str = prepareStringAndNextToken(stopOnComma, char) ?: return Token.STRING_NULL
                this.strBuff = str
                if (newLined) {
                    cur--
                    newLined = false
                }
                return Token.STRING
            }

            if (ignoreIndex != null && index == ignoreIndex) {
                ignoreIndex = null
                currentIndent++
                Debugging.logCustom { "[TokenStream.nextToken] Skipped '$char' at $index (currentIndent=$currentIndent)" }
                return@whileNotEOFIndexed
            }
            if (char == ' ') {
                currentIndent++
                leadingSpace++
            }else when(char) {
                ':' -> return requireWhitespaceResult(Token.COLON)
                ',' -> return if (stopOnComma) withIncreaseIndent(Token.COMMA)
                              else requireWhitespaceResult(Token.COMMA)
                '-' -> return requireWhitespaceResult(Token.MULTILINE_LIST_FLAG)
                '?' -> return requireWhitespaceResult(Token.EXPLICIT_MAPPING_KEY)

                '{' -> return withIncreaseIndent(Token.MAP_BEGIN)
                '}' -> return withIncreaseIndent(Token.MAP_END)
                '[' -> return withIncreaseIndent(Token.LIST_BEGIN)
                ']' -> return withIncreaseIndent(Token.LIST_END)


                '\n', '\r' -> {
                    newLined = true
                    currentIndent = 0
                    leadingSpace = 0
                }

                '#' -> {
                    this.skipLine()
                    currentIndent = 0
                }

                else -> {
                    val str = prepareStringAndNextToken(stopOnComma, char) ?: return Token.STRING_NULL
                    this.strBuff = str
                    return Token.STRING
                }
            }
        }
        return null
    }

    /**
     * Reads quoted or unquoted string, escaping chars.
     * Stores the string to [strBuff].
     *
     * Always read a next token after the string being read, and adds to [reuseTokenStack]
     */
    private fun prepareStringAndNextToken(stopOnComma: Boolean, begin: Char) = when (begin) {
        SINGLE_QUOTATION_CHAR -> {
            quoted = true
            readSingleQuotedString()
        }

        DOUBLE_QUOTATION_CHAR -> {
            quoted = true
            readDoubleQuotedString()
        }

        else -> { // unquoted
            quoted = false
            readUnquotedString(stopOnComma, begin).optimizeNull()
        }
    }

    ///////////////////////////////////////////////////////////
    //////////////// BIT STATE /////////////////////////////////
    ///////////////////////////////////////////////////////////

    inline fun setFlags(flags: Int, value: Boolean) {
        stateFlags = if (value) {
            stateFlags or flags
        } else {
            stateFlags and flags.inv()
        }
    }
    inline fun hasAllFlags(flags: Int): Boolean {
        return (stateFlags and flags) == flags
    }
}
private const val FLAG_QUOTED = 1 shl 0              // 0b00000001
private const val FLAG_NEW_LINED = 1 shl 1           // 0b00000010
private const val FLAG_LATEST_FAILED_AS_TOKEN = 1 shl 2 // 0b00000100
internal const val SINGLE_QUOTATION_CHAR = '\''
internal const val DOUBLE_QUOTATION_CHAR = '"'

@OptIn(ExperimentalContracts::class)
internal inline fun TokenStream.whileNotEOF(block: (char: Char) -> Unit): Nothing? {
    contract {
        callsInPlace(block, InvocationKind.UNKNOWN)
    }
    while (!endOfInput) {
        block(source[cur++]) // don't change
    }
    return null
}

@OptIn(ExperimentalContracts::class)
internal inline fun TokenStream.whileNotEOFIndexed(block: (char: Char, idx: Int) -> Unit): Nothing? {
    contract {
        callsInPlace(block, InvocationKind.UNKNOWN)
    }
    while (!endOfInput) {
        block(source[cur++], cur) // don't change
    }
    return null
}

/**
 * Move [TokenStream.cur] to the last unsatisfying point
 */
@OptIn(ExperimentalContracts::class)
internal inline fun TokenStream.skipIf(crossinline block: (char: Char) -> Boolean) {
    contract {
        callsInPlace(block, InvocationKind.UNKNOWN)
    }
    while (!endOfInput) {
        if (block(source[cur])) {// don't change
            cur++
        } else {
            break
        }
    }
}

/**
 * Move [TokenStream.cur] to the last unsatisfying point
 */
@OptIn(ExperimentalContracts::class)
internal inline fun TokenStream.countSkipIf(crossinline block: (char: Char) -> Boolean): Int {
    contract {
        callsInPlace(block, InvocationKind.UNKNOWN)
    }
    val start = cur
    while (!endOfInput) {
        if (block(source[cur])) {// don't change
            cur++
        } else {
            break
        }
    }
    return cur - start
}

@OptIn(ExperimentalContracts::class)
internal inline fun TokenStream.whileNotEOFWithBegin(begin: Char, block: (char: Char) -> Unit): Nothing? {
    contract {
        callsInPlace(block, InvocationKind.AT_LEAST_ONCE)
    }
    block(begin)
    while (!endOfInput) {
        block(source[cur++])
    }
    return null
}


@Suppress("UNCHECKED_CAST")
private class Stack<T> {
    @JvmField
    var cur = 0

    @JvmField
    var currentSize = 64

    @JvmField
    var content: Array<Any?> = arrayOfNulls(currentSize)

    fun increase() {
        val new = content.size.let { it + it.shr(1) }
        currentSize = new
        content = content.copyOf(currentSize)
    }

    fun add(value: T) {
        if (cur == currentSize) {
            increase()
        }
        content[cur++] = value
    }

    fun popOrNull(): T? {
        if (cur == 0) {
            return null
        }
        return content[--cur] as T
    }
}

