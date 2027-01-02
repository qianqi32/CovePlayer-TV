package com.coveplayer.client

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneSourceTest {
    @Test fun endpointsAndRedaction() {
        val value = java.util.UUID.randomUUID().toString()
        val form = JSONObject().put("scope", "account").put("provider", "LogVar v2")
            .put("endpoint", "https://example.org/api?token=$value").put("enabled", "on")
        val source = PhoneSource("danmaku", form)
        assertTrue(source.enabled)
        assertFalse(source.summary.contains(value))
        form.put("provider", "弹弹Play")
        assertTrue(runCatching { PhoneSource("danmaku", form) }.isFailure)
        form.put("appId", value).put("appSecret", value)
        assertEquals(2, PhoneSource("danmaku", form).fields.size)
        for (bad in listOf("http://example.org", "https://user@example.org", "https://example.org/?redirect=1")) {
            form.put("endpoint", bad)
            assertTrue(runCatching { PhoneSource("danmaku", form) }.isFailure)
        }
    }

    @Test fun subtitleFields() {
        val value = java.util.UUID.randomUUID().toString()
        val form = JSONObject().put("scope", "local").put("provider", "ASSRT").put("assrt", value)
        assertEquals(listOf(value), PhoneSource("onlineSubs", form).fields)
        form.put("provider", "OpenSubtitles").put("apiKey", value).put("username", "name")
        assertTrue(runCatching { PhoneSource("onlineSubs", form) }.isFailure)
        val source = PhoneSource("onlineSubs", form.put("password", value))
        assertTrue(source.local)
        assertFalse(source.summary.contains(value))
        assertEquals(listOf(value, "name", value), source.fields)
    }
}
