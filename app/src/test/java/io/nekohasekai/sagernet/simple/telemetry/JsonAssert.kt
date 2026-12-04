package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue

/** org.json keeps no key order: [actual] has exactly the keys and values of [expected]. */
fun assertJson(expected: String, actual: JSONObject) {
    assertTrue("expected $expected, got $actual", same(JSONObject(expected), actual))
}

private fun same(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject ->
        a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { same(a.opt(it), b.opt(it)) }
    a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.opt(it), b.opt(it)) }
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    else -> a == b
}
