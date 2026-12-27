package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class JsonMiniTest {
    @Test
    fun `string escapes every special and control character`() {
        assertEquals("\"a\\\"b\\\\c\\nd\\re\\tf\"", JsonMini.string("a\"b\\c\nd\re\tf"))
        assertEquals("\"\\u0000\\u001f\"", JsonMini.string("\u0000\u001f"))
        assertEquals("\"francés ☃\"", JsonMini.string("francés ☃"))
        assertEquals("\"\"", JsonMini.string(""))
    }

    @Test
    fun `string field validates quotes and unescapes every escape`() {
        assertEquals("x", JsonMini.stringField("""{"a":"x"}""", "a"))
        assertEquals("a\"b\\c/d\ne\rf\tg", JsonMini.stringField("""{"a":"a\"b\\c\/d\ne\rf\tg"}""", "a"))
        assertEquals("A", JsonMini.stringField("""{"a":"\u0041"}""", "a"))
        assertEquals("", JsonMini.stringField("""{"a":""}""", "a"))
        assertNull(JsonMini.stringField("""{"a":1}""", "a"))
        assertNull(JsonMini.stringField("""{"a":""}""", "b"))
        assertNull(JsonMini.stringField("""{"a":"}""", "a"))
        assertEquals("\"", JsonMini.stringField("""{"a":"\""}""", "a"))
    }

    @Test
    fun `unescape tolerates unknown escapes and invalid unicode`() {
        assertEquals("aq", JsonMini.stringField("""{"a":"a\q"}""", "a"))
        assertEquals("ab", JsonMini.stringField("""{"a":"a\b"}""", "a"))
        assertEquals("af", JsonMini.stringField("""{"a":"a\f"}""", "a"))
        assertEquals("a", JsonMini.stringField("""{"a":"a\u12zz"}""", "a"))
        assertEquals("aሴx", JsonMini.stringField("""{"a":"a\u1234x"}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"\u12"}""", "a"))
        assertEquals("", JsonMini.stringField("""{"a":"\u"}""", "a"))
    }

    @Test
    fun `int field parses digits signs and rejects anything else`() {
        assertEquals(42, JsonMini.intField("""{"n":42}""", "n"))
        assertEquals(-7, JsonMini.intField("""{"n":-7}""", "n"))
        assertNull(JsonMini.intField("""{"n":1.5}""", "n"))
        assertNull(JsonMini.intField("""{"n":+2}""", "n"))
        assertNull(JsonMini.intField("""{"n":99999999999999999999}""", "n"))
        assertNull(JsonMini.intField("""{"n":""}""", "n"))
        assertNull(JsonMini.intField("""{"n":"4"}""", "n"))
    }

    @Test
    fun `bool field only accepts true and false`() {
        assertEquals(true, JsonMini.boolField("""{"b":true}""", "b"))
        assertEquals(false, JsonMini.boolField("""{"b":false}""", "b"))
        assertNull(JsonMini.boolField("""{"b":1}""", "b"))
        assertNull(JsonMini.boolField("""{"b":true}""", "x"))
    }

    @Test
    fun `raw value walks nested objects arrays and whitespace`() {
        val json = """{"outer":{"a":1,"b":[2,{"c":3}]},"target" :  "v" ,"z":null}"""
        assertEquals("\"v\"", JsonMini.rawValue(json, "target"))
        assertEquals("null", JsonMini.rawValue(json, "z"))
        assertEquals("{\"a\":1,\"b\":[2,{\"c\":3}]}", JsonMini.rawValue("""{"k":{"a":1,"b":[2,{"c":3}]}}""", "k"))
        assertEquals("[1, 2]", JsonMini.rawValue("""{"k":[1, 2]}""", "k"))
        assertEquals("x", JsonMini.rawValue("""{"k":x""", "k"))
        assertEquals("{\"a\":1}", JsonMini.rawValue("""{"k":{"a":1}""", "k"))
        assertNull(JsonMini.rawValue("""{"k":""", "k"))
        assertNull(JsonMini.rawValue("""{"k"}""", "k"))
        assertNull(JsonMini.rawValue("""{"other":1}""", "k"))
        assertEquals("", JsonMini.rawValue("""{"k": }""", "k"))
        assertEquals("", JsonMini.rawValue("""{"k":}""", "k"))
        assertNull(JsonMini.rawValue("""{"k":"unterminated}""", "k"))
        assertNull(JsonMini.rawValue("""{"k":{"a":1""", "k"))
        assertNull(JsonMini.rawValue("""{"k":""", "k"))
    }

    @Test
    fun `string value accepts only quoted values`() {
        assertEquals("hi", JsonMini.stringValue("""{"a":"hi"}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":12}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":"}""", "a"))
        assertEquals("", JsonMini.stringValue("""{"a":"\u12zz"}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":12}""", "a"))
        assertNull(JsonMini.stringValue("""{"b":"hi"}""", "a"))
    }

    @Test
    fun `strict object canonicalizes nested values and keeps the last duplicate`() {
        assertEquals("""{"a":1,"b":"x"}""", JsonMini.strictObject(""" { "a" : 1 , "b" : "x" } """))
        assertEquals("""{"a":2}""", JsonMini.strictObject("""{"a":1,"a":2}"""))
        assertEquals("""{"o":{"x":[true,false,null,-1.5e3]}}""", JsonMini.strictObject("""{"o":{"x":[true,false,null,-1.5e3]}}"""))
        assertEquals("""{"s":"a\"b"}""", JsonMini.strictObject("""{"s":"a\"b"}"""))
        assertEquals("{}", JsonMini.strictObject("{}"))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a":1,}"""))
        assertNull(JsonMini.strictObject(""))
        assertNull(JsonMini.strictObject("   "))
        assertNull(JsonMini.strictObject("[]"))
        assertNull(JsonMini.strictObject("""{"a":1} trailing"""))
        assertNull(JsonMini.strictObject("""{"a":1"""))
        assertNull(JsonMini.strictObject("""{"a":}"""))
        assertNull(JsonMini.strictObject("""{"a" 1}"""))
        assertNull(JsonMini.strictObject("""{"a":1 "b":2}"""))
        assertNull(JsonMini.strictObject("""{"a":bad}"""))
        assertNull(JsonMini.strictObject("""{"a":01}"""))
        assertNull(JsonMini.strictObject("""{"a":.5}"""))
        assertNull(JsonMini.strictObject("""{"a":1.}"""))
        assertNull(JsonMini.strictObject("""{"a":+1}"""))
        assertNull(JsonMini.strictObject("""{"a":NaN}"""))
        assertNull(JsonMini.strictObject("""{"a":[1 2]}"""))
        assertNull(JsonMini.strictObject("""{"a":[1"""))
        assertNull(JsonMini.strictObject("""{"a":"unterminated}"""))
    }

    @Test
    fun `strict object arrays primitives exponents and unicode escapes`() {
        assertEquals("""{"a":[]}""", JsonMini.strictObject("""{"a":[ ]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1,]}"""))
        assertEquals("""{"a":[1,2,3]}""", JsonMini.strictObject("""{"a":[1, 2 ,3]}"""))
        assertEquals("""{"a":["x",true]}""", JsonMini.strictObject("""{"a":["x", true]}"""))
        assertEquals("""{"a":1e-2}""", JsonMini.strictObject("""{"a":1e-2}"""))
        assertEquals("""{"a":-0}""", JsonMini.strictObject("""{"a":-0}"""))
        assertEquals("""{"a":0.25}""", JsonMini.strictObject("""{"a":0.25}"""))
        assertEquals("""{"a":"A"}""", JsonMini.strictObject("""{"a":"\u0041"}"""))
        assertEquals("""{"a":"/"}""", JsonMini.strictObject("""{"a":"\/"}"""))
        assertEquals("""{"a":""}""", JsonMini.strictObject("""{"a":""}"""))
        assertEquals("""{"a":0}""", JsonMini.strictObject("""{"a":0}"""))
        assertNull(JsonMini.strictObject("""{"a":[true"""))
        assertNull(JsonMini.strictObject("""{"a":[bad]}"""))
        assertNull(JsonMini.strictObject("""{"a":nullx}"""))
        assertNull(JsonMini.strictObject("""{"a":1.2.3}"""))
    }

    @Test
    fun `fields find values with spaces and at the edges`() {
        assertEquals("v", JsonMini.stringField("""{"a" : "v"}""", "a"))
        assertEquals("v", JsonMini.stringField("""{"a": "v" }""", "a"))
        assertEquals("v", JsonMini.stringField("""{"a":"v"}""", "a"))
        assertEquals("v", JsonMini.stringField("""{"b":1, "z" : "v"}""", "z"))
        assertNull(JsonMini.stringField("""{"a": }""", "a"))
        assertNull(JsonMini.stringField("""{"a":}""", "a"))
        assertNull(JsonMini.stringField("""{"a":""", "a"))
        assertNull(JsonMini.stringField("""{"a":"bad}""", "a"))
        assertNull(JsonMini.stringField("""{"a":""", "x"))
        assertEquals(12, JsonMini.intField("""{"a":12}""", "a"))
        assertEquals(12, JsonMini.intField("""{"a": 12 }""", "a"))
        assertEquals(12, JsonMini.intField("""{"a":12""", "a"))
        assertNull(JsonMini.intField("""{"a":""", "a"))
        assertEquals("v", JsonMini.stringField("""{"pre":"}","a":"v"}""", "a"))
        assertNull(JsonMini.stringField("""{"pre":"unterminated}""", "a"))
        assertNull(JsonMini.stringField("""{"a" """, "a"))
        assertNull(JsonMini.stringField("{\"a\" : \"", "a"))
    }

    @Test
    fun `raw value handles escaped quotes and nested strings`() {
        assertEquals("v", JsonMini.stringValue("""{"x":"a\"b","k":"v"}""", "k"))
        assertEquals("""{"x":1}""", JsonMini.stringValue("""{"k":"{\"x\":1}"}""", "k"))
        assertEquals("""{"nested":"x"}""", JsonMini.rawValue("""{"k":{"nested":"x"}""", "k"))
        assertNull(JsonMini.rawValue("""{"k":{"nested":"x""", "k"))
        assertNull(JsonMini.stringValue("""{"k":"a" }""", "x"))
        assertNull(JsonMini.rawValue("""{"k""", "k"))
        assertEquals("", JsonMini.rawValue("""{"k":}""", "k"))
        assertEquals("", JsonMini.rawValue("""{"k": }""", "k"))
        assertEquals("1", JsonMini.rawValue("""{"k":1}""", "k"))
        assertEquals("1", JsonMini.rawValue("""{"k":1,"b":2}""", "k"))
    }

    @Test
    fun `string field values with backslashes before quotes`() {
        assertEquals("a\\b", JsonMini.stringField("""{"a":"a\\b"}""", "a"))
        assertEquals("a\"b", JsonMini.stringField("""{"a":"a\"b"}""", "a"))
        assertEquals("a/b", JsonMini.stringField("""{"a":"a\/b"}""", "a"))
        assertEquals("a\nb", JsonMini.stringField("""{"a":"a\nb"}""", "a"))
        assertEquals("a\rb", JsonMini.stringField("""{"a":"a\rb"}""", "a"))
        assertEquals("a\tb", JsonMini.stringField("""{"a":"a\tb"}""", "a"))
        assertEquals("aAb", JsonMini.stringField("""{"a":"a\u0041b"}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"a\""", "a"))
    }

    @Test
    fun `strict object tolerates whitespace around every structural token`() {
        assertEquals("{}", JsonMini.strictObject(" { } "))
        assertEquals("""{"a":1}""", JsonMini.strictObject(" { \"a\" : 1 } "))
        assertEquals("""{"a":1,"b":2}""", JsonMini.strictObject("""{ "a" : 1 , "b" : 2 }"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a":1 , }"""))
        assertEquals("""{"a":[]}""", JsonMini.strictObject("""{"a":[ ]}"""))
        assertEquals("""{"a":[1,2]}""", JsonMini.strictObject("""{"a":[ 1 , 2 ]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1 , ]}"""))
        assertEquals("""{"a":{}}""", JsonMini.strictObject("""{"a":{ }}"""))
        assertEquals("""{"a":{"b":1}}""", JsonMini.strictObject("""{"a":{ "b" : 1 }}"""))
        assertNull(JsonMini.strictObject("""{ "a" : }"""))
        assertNull(JsonMini.strictObject("""{ "a" 1 }"""))
    }

    @Test
    fun `strict object rejects malformed nested objects and arrays`() {
        assertNull(JsonMini.strictObject("""{"a":{ , }}"""))
        assertNull(JsonMini.strictObject("""{"a":{ "b" }}"""))
        assertNull(JsonMini.strictObject("""{"a":{ "b" : }}"""))
        assertNull(JsonMini.strictObject("""{"a":{"b":1"""))
        assertNull(JsonMini.strictObject("""{"a":[ , ]}"""))
        assertNull(JsonMini.strictObject("""{"a":[1 ,, 2]}"""))
        assertNull(JsonMini.strictObject("""{"a":[1 2]}"""))
        assertNull(JsonMini.strictObject("""{"a":[1,2 3]}"""))
        assertNull(JsonMini.strictObject("""{"a":[1,2"""))
        assertNull(JsonMini.strictObject("""{"a":["x" "y"]}"""))
        assertNull(JsonMini.strictObject("""{"a":["x"""))
        assertNull(JsonMini.strictObject("""{"a":1} {"b":2}"""))
        assertNull(JsonMini.strictObject("""{"a":{"b":1}}x"""))
    }

    @Test
    fun `raw value handles whitespace and truncated quoted names`() {
        assertEquals("1", JsonMini.rawValue("""{ "a" : 1 }""", "a"))
        assertEquals("1", JsonMini.rawValue(""" { "a" : 1 } """, "a"))
        assertNull(JsonMini.rawValue("   ", "a"))
        assertEquals("", JsonMini.rawValue("""{ "a" : }""", "a"))
        assertNull(JsonMini.rawValue("""{ "a" """, "a"))
    }

    @Test
    fun `strict object covers whitespace before closing braces and array items`() {
        assertEquals("{}", JsonMini.strictObject("{ }"))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a":1 }"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a" : 1}"""))
        assertEquals("""{"a":1,"b":2}""", JsonMini.strictObject("""{"a":1 ,"b":2}"""))
        assertEquals("""{"a":1,"b":2}""", JsonMini.strictObject("""{"a":1 , "b":2}"""))
        assertEquals("""{"a":[]}""", JsonMini.strictObject("""{"a":[ ]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1 ]}"""))
        assertEquals("""{"a":[1,2]}""", JsonMini.strictObject("""{"a":[1, 2]}"""))
        assertEquals("""{"a":[1,2]}""", JsonMini.strictObject("""{"a":[1 ,2]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1, ]}"""))
        assertNull(JsonMini.strictObject("""{"a":1"""))
        assertNull(JsonMini.strictObject("""{"a":[1,2"""))
        assertNull(JsonMini.strictObject("""{"a":[1,2}"""))
        assertNull(JsonMini.strictObject("""{"a":{"b":1}"""))
        assertNull(JsonMini.strictObject("""{"a":1,"b"}"""))
        assertNull(JsonMini.strictObject("""{"a":1,"b":}"""))
        assertNull(JsonMini.strictObject("""{"a":1,}x"""))
    }

    @Test
    fun `raw value handles a nested unterminated quoted value`() {
        assertNull(JsonMini.rawValue("""{"a":"x""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x}""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x""", "a"))
        assertEquals("[1]", JsonMini.rawValue("""{"a":[1]}""", "a"))
        assertEquals("true", JsonMini.rawValue("""{"a":true}""", "a"))
        assertEquals("null", JsonMini.rawValue("""{"a":null}""", "a"))
        assertEquals("1", JsonMini.rawValue("""{"a":1}""", "a"))
    }

    @Test
    fun `malformed short and truncated values are rejected or read to the delimiter`() {
        assertNull(JsonMini.stringField("""{"a":}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":1}""", "a"))
        assertNull(JsonMini.rawValue("""{"a":""", "a"))
        assertNull(JsonMini.rawValue("""{"a":"x""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x,""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x}""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x]""", "a"))
        assertEquals("x y", JsonMini.rawValue("""{"a":x y}""", "a").orEmpty().trim())
    }

    @Test
    fun `short and truncated raw values hit the length and end guards`() {
        assertNull(JsonMini.stringField("""{"a":1}""", "a"))
        assertNull(JsonMini.stringField("""{"a":xy}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":1}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":xy}""", "a"))
        assertNull(JsonMini.rawValue("""{"a":""", "a"))
        assertNull(JsonMini.rawValue("""{"a":"x""", "a"))
    }

    @Test
    fun `primitive values end at comma brace bracket and whitespace`() {
        assertEquals("x", JsonMini.rawValue("""{"a":x,""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x}""", "a"))
        assertEquals("x", JsonMini.rawValue("""{"a":x]""", "a"))
        assertEquals("x y", JsonMini.rawValue("""{"a":x y}""", "a"))
        assertEquals("x y", JsonMini.rawValue("""{"a":x y""", "a"))
    }

    @Test
    fun `strict object and array cover empty whitespace and literal values`() {
        assertEquals("{}", JsonMini.strictObject("{}"))
        assertEquals("{}", JsonMini.strictObject("{   }"))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{ "a" : 1 }"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a" : 1 }"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a": 1}"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a":1 }"""))
        assertEquals("""{"a":1}""", JsonMini.strictObject("""{"a":1 , }"""))
        assertEquals("""{"a":[]}""", JsonMini.strictObject("""{"a":[]}"""))
        assertEquals("""{"a":[]}""", JsonMini.strictObject("""{"a":[ ]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1 ]}"""))
        assertEquals("""{"a":[1]}""", JsonMini.strictObject("""{"a":[1 , ]}"""))
        assertEquals("""{"a":[1,2]}""", JsonMini.strictObject("""{"a":[1 , 2]}"""))
        assertEquals("""{"a":true}""", JsonMini.strictObject("""{"a":true}"""))
        assertEquals("""{"a":false}""", JsonMini.strictObject("""{"a":false}"""))
        assertEquals("""{"a":null}""", JsonMini.strictObject("""{"a":null}"""))
        assertNull(JsonMini.strictObject("""{ "a" 1 }"""))
        assertNull(JsonMini.strictObject("""{ "a" : }"""))
    }

    @Test
    fun `truncated objects and arrays stop at each bounds guard`() {
        val truncated = listOf(
            "{", "{ ", "{\"a\"", "{\"a\" ", "{\"a\":", "{\"a\": ",
            "{\"a\":1", "{\"a\":1,", "{\"a\":1, ", "{\"a\":[",
            "{\"a\":[ ", "{\"a\":[1", "{\"a\":[1,", "{\"a\":[1, ",
            "{\"a\":{", "{\"a\":{ ", "{\"a\":{\"b\"", "{\"a\":{\"b\":",
        )
        for (raw in truncated) assertNull(raw, JsonMini.strictObject(raw))
        assertNull(JsonMini.stringField("""{"a":1}""", "a"))
        assertNull(JsonMini.stringField("""{"a":xy}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":1}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":xy}""", "a"))
    }

    @Test
    fun `json string field rejects non string raw shapes`() {
        assertNull(JsonMini.stringField("""{"a":x}""", "a"))
        assertNull(JsonMini.stringField("""{"a":xy}""", "a"))
        assertNull(JsonMini.stringField("""{"a":1x}""", "a"))
        assertNull(JsonMini.stringField("""{"a":1}""", "a"))
        assertNull(JsonMini.stringField("""{"a":""", "a"))
        assertNull(JsonMini.stringField("""{"a":"unterminated}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"}""", "a"))
        assertNull(JsonMini.stringField("""{"a" : }\n""", "a"))
    }

    @Test
    fun `json int field rejects empty minus and quoted shapes`() {
        assertNull(JsonMini.intField("""{"n":}""", "n"))
        assertNull(JsonMini.intField("""{"n": }""", "n"))
        assertNull(JsonMini.intField("""{"n":-}""", "n"))
        assertNull(JsonMini.intField("""{"n":--1}""", "n"))
        assertNull(JsonMini.intField("""{"n":"1"}""", "n"))
        assertNull(JsonMini.intField("""{"n":x}""", "n"))
        assertEquals(0, JsonMini.intField("""{"n":0}""", "n"))
        assertEquals(-2147483648, JsonMini.intField("""{"n":-2147483648}""", "n"))
        assertNull(JsonMini.intField("""{"n":2147483648}""", "n"))
    }

    @Test
    fun `json raw and string value handle truncated and malformed input`() {
        assertNull(JsonMini.rawValue("", "a"))
        assertNull(JsonMini.rawValue("{", "a"))
        assertNull(JsonMini.rawValue("}", "a"))
        assertNull(JsonMini.rawValue("{\"a\" 1}", "a"))
        assertNull(JsonMini.rawValue("{\"a\":1", "b"))
        assertEquals("{\"b\":1}", JsonMini.rawValue("{\"a\":{\"b\":1}", "a"))
        assertNull(JsonMini.rawValue("{\"a\":[1}", "a"))
        assertNull(JsonMini.rawValue("{\"a\":\"\\", "a"))
        assertNull(JsonMini.rawValue("{\"a\":\"\\u12\"}", "a"))
        assertNull(JsonMini.rawValue("{\"a\":\"\\u12", "a"))
        assertEquals("1", JsonMini.rawValue("{\"a\":1}", "a"))
        assertEquals("true", JsonMini.rawValue("{\"a\":true}", "a"))
        assertEquals("", JsonMini.rawValue("{\"a\":}", "a"))
        assertNull(JsonMini.stringValue("""{"a":1}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":x}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":"}""", "a"))
        assertEquals("", JsonMini.stringValue("""{"a":""}""", "a"))
    }

    @Test
    fun `json unescape handles invalid unicode and unknown escapes`() {
        assertEquals("aሴ", JsonMini.stringField("""{"a":"a\u1234"}""", "a"))
        assertEquals("aq", JsonMini.stringField("""{"a":"a\q"}""", "a"))
    }

    @Test
    fun `json strict object rejects malformed arrays and literals`() {
        assertNull(JsonMini.strictObject("{"))
        assertNull(JsonMini.strictObject("}"))
        assertNull(JsonMini.strictObject("{\"a\"}"))
        assertNull(JsonMini.strictObject("{\"a\":,}"))
        assertNull(JsonMini.strictObject("{\"a\":}"))
        assertNull(JsonMini.strictObject("{\"a\":1,,}"))
        assertNull(JsonMini.strictObject("{\"a\":["))
        assertNull(JsonMini.strictObject("{\"a\":[,"))
        assertNull(JsonMini.strictObject("{\"a\":[1,,2]}"))
        assertNull(JsonMini.strictObject("{\"a\":[1 2]}"))
        assertNull(JsonMini.strictObject("{\"a\":\"\\u12\"}"))
        assertNull(JsonMini.strictObject("{\"a\":tru}"))
        assertNull(JsonMini.strictObject("{\"a\":00}"))
        assertNull(JsonMini.strictObject("{\"a\":1e}"))
        assertNull(JsonMini.strictObject("{\"a\":1e+}"))
        assertEquals("""{"a":[true,false,null]}""", JsonMini.strictObject("{\"a\":[true,false,null]}"))
        assertEquals("""{"a":{"b":[1,2]}}""", JsonMini.strictObject("{\"a\":{\"b\":[1,2]}}"))
        assertEquals("""{"a":1E+3}""", JsonMini.strictObject("{\"a\":1E+3}"))
        assertEquals("""{"a":1.25e-3}""", JsonMini.strictObject("{\"a\":1.25e-3}"))
    }

    @Test
    fun `string and string field reject every malformed quote shape`() {
        assertNull(JsonMini.stringField("""{"a":x}""", "a"))
        assertNull(JsonMini.stringField("""{"a":xy}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"x}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":x}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":xy}""", "a"))
        assertNull(JsonMini.stringValue("""{"a":"x}""", "a"))
    }

    @Test
    fun `raw field and unescape handle trailing backslashes and unicode edges`() {
        assertEquals("a", JsonMini.stringField("""{"a":"a\u"}""", "a"))
        assertEquals("a", JsonMini.stringField("""{"a":"a\u1"}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"a\u123"}""", "a"))
        assertEquals("a", JsonMini.stringField("""{"a":"a\u123z"}""", "a"))
        assertNull(JsonMini.stringField("""{"a":"a\u12"}""", "a"))
    }

    @Test
    fun `strict object walks whitespace in every structural position`() {
        val cases = listOf(
            """{ "a" : 1 }""",
            """{"a":1 }""",
            """{"a" : 1}""",
            """{	"a"	:	1	}""",
            """{"a":1,"b":2}""",
            """{"a":1 , "b": 2 }""",
            """{"a":[ ]}""",
            """{"a":[1 ]}""",
            """{"a":[ 1 ]}""",
            """{"a":[1 , 2 ]}""",
            """{"a":[ 1 , 2 ]}""",
            """{"a":[1,] }""",
            """{"a":[1, ]}""",
            """{"a":{ }}""",
            """{"a":{ "b" : 1 }}""",
            """{"a":{"b":1}}""",
            """{"a":"x"}""",
            """{"a":true}""",
            """{"a":false}""",
            """{"a":null}""",
            """{"a":-1}""",
            """{"a":0}""",
            """{"a":-0}""",
            """{"a":12.34e+5}""",
        )
        for (raw in cases) {
            val out = JsonMini.strictObject(raw)
            assertNotNull("deberia aceptar $raw", out)
            assertEquals(raw.filterNot { it.isWhitespace() }.replace(",]", "]"), out)
        }
    }

    @Test
    fun `strict object rejects malformed values at every parser guard`() {
        val bad = listOf(
            """{"a":}""",
            """{"a": }""",
            """{"a":""",
            """{"a":""",
            """{"a":}""",
            """{"a" : }""",
            """{"a" 1}""",
            """{"a":1 "b":2}""",
            """{"a":1,,}""",
            """{"a":,}""",
            """{"a":{}""",
            """{"a":{""",
            """{"a":{"b"}""",
            """{"a":{"b":}}""",
            """{"a":{"b":1}""",
            """{"a":[}""",
            """{"a":[1}""",
            """{"a":[1,}""",
            """{"a":[1,2}""",
            """{"a":[1 2]}""",
            """{"a":["x" "y"]}""",
            """{"a":["x""",
            """{"a":[,"]}""",
            """{"a":[,]}""",
            """{"a":bad}""",
            """{"a":01}""",
            """{"a":.5}""",
            """{"a":1.}""",
            """{"a":+1}""",
            """{"a":1e}""",
            """{"a":1e-}""",
            """{"a":1} y""",
            """{"a":1}   x""",
            """{""",
            """{ """,
            """{"a" """,
            """{"a":"x" """,
        )
        for (raw in bad) {
            assertNull(raw, JsonMini.strictObject(raw))
        }
    }

    @Test
    fun `raw value covers every scanning branch`() {
        assertEquals("1", JsonMini.rawValue("""{"a":1}""", "a"))
        assertEquals("1", JsonMini.rawValue("""{"a" : 1}""", "a"))
        assertEquals("1", JsonMini.rawValue("""{"a": 1}""", "a"))
        assertEquals("1", JsonMini.rawValue("""{ "a" : 1 }""", "a"))
        assertNull(JsonMini.rawValue("""{"a" """, "a"))
        assertNull(JsonMini.rawValue("""{"a" : """, "a"))
        assertEquals("", JsonMini.rawValue("""{"a":}""", "a"))
        assertEquals("", JsonMini.rawValue("""{"a": }""", "a"))
        assertNull(JsonMini.rawValue("""{"a":""", "a"))
        assertEquals("\"x\"", JsonMini.rawValue("""{"a":"x"}""", "a"))
        assertEquals("{\"b\":[1]}", JsonMini.rawValue("""{"a":{"b":[1]},"c":2}""", "a"))
        assertEquals("[1,[2]]", JsonMini.rawValue("""{"a":[1,[2]]}""", "a"))
        assertEquals("{\"b\":[1]}", JsonMini.rawValue("""{"a":{"b":[1]}""", "a"))
        assertNull(JsonMini.rawValue("""{"a":"\u12"}""", "a"))
        assertNull(JsonMini.rawValue("""{"a":{"b":"x""", "a"))
        assertNull(JsonMini.rawValue("""{"a":""", "a"))
        assertNull(JsonMini.rawValue("""{"x":{"a":1}}""", "a"))
        assertNull(JsonMini.rawValue("""{"x":[{"a":1}]}""", "a"))
        assertEquals("1", JsonMini.rawValue("""{"x":0,"a":1}""", "a"))
    }

    @Test
    fun `literals that collide in hashCode are still rejected`() {
        for (raw in listOf("trvF", "faltF", "numM")) {
            assertNull(raw, JsonMini.strictObject("""{"a":$raw}"""))
        }
    }
}
