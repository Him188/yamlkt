package net.mamoe.yamlkt

import kotlin.test.Test
import kotlin.test.assertEquals

internal class QuotedScalarDecodeTest {

    @Test
    fun quotedNumericValueStaysString() {
        val map = Yaml.decodeMapFromString("psalter: '148'")
        assertEquals("148", map["psalter"])
    }

    @Test
    fun quotedNumericValueFollowedByAnotherEntry() {
        val map = Yaml.decodeMapFromString("a: '148'\nb: '149'")
        assertEquals("148", map["a"])
        assertEquals("149", map["b"])
    }

    @Test
    fun quotedNumericKeyStaysString() {
        val map = Yaml.decodeMapFromString("'0101': x")
        assertEquals("x", map["0101"])
    }
}
