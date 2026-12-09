package com.cluefolk.sdk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalMergePageTest {
    private val source = "00000000-0000-4000-8000-000000000001"

    @Test fun confirmedSourcesCanContinueOnAnotherPage() {
        val page = LocalMergePage(JSONObject("""{"sources":["$source"],"nextCursor":"$source"}"""))
        assertEquals(listOf(source), page.sources)
        assertEquals(source, page.next)
    }

    @Test fun emptyCatalogCompletes() {
        val page = LocalMergePage(JSONObject("""{"sources":[],"nextCursor":""}"""))
        assertTrue(page.sources.isEmpty())
        assertEquals("", page.next)
    }

    @Test fun rejectsMalformedAndNonProgressingPages() {
        for (value in listOf(
            """{"sources":null,"nextCursor":""}""",
            """{"sources":["$source","$source"],"nextCursor":""}""",
            """{"sources":["other account"],"nextCursor":""}""",
            """{"sources":[],"nextCursor":"$source"}""",
            """{"sources":["$source"],"nextCursor":"not a cursor"}""",
        )) assertTrue(value, runCatching { LocalMergePage(JSONObject(value)) }.isFailure)
    }
}
