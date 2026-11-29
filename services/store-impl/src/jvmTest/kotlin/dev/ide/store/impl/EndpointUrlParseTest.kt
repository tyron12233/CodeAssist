package dev.ide.store.impl

import dev.ide.platform.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EndpointUrlParseTest {
    private fun parse(json: String) = SupabaseAiCreditsService.parseEndpointUrl(JsonReader.parseOrNull(json), "mcp_relay")

    @Test
    fun `a published https root is taken, without a trailing slash`() {
        assertEquals("https://relay.example.dev", parse("""{"mcp_relay":"https://relay.example.dev/"}"""))
        assertEquals("https://relay.example.dev:8443/v2", parse("""{"mcp_relay":" https://relay.example.dev:8443/v2 "}"""))
    }

    @Test
    fun `anything else is ignored, so the built-in relay stays`() {
        assertNull(parse("""{}"""))
        assertNull(parse("""{"mcp_relay":"http://relay.example.dev"}"""))
        assertNull(parse("""{"mcp_relay":"https://relay.example.dev/?x=1"}"""))
        assertNull(parse("""{"mcp_relay":"https://user@relay.example.dev"}"""))
        assertNull(parse("""{"mcp_relay":42}"""))
        assertNull(parse("""not json"""))
    }
}
