package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.Assert.assertTrue

/** org.json keeps no key order: [actual] has exactly the keys and values of [expected]. */
fun assertJson(expected: String, actual: JSONObject) {
    assertTrue("expected $expected, got $actual", JSONObject(expected).similar(actual))
}
