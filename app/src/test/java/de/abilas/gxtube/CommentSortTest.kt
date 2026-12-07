package de.abilas.gxtube

import com.grack.nanojson.JsonParser
import de.abilas.gxtube.data.CommentSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommentSortTest {

    @Test
    fun findsInitialTokenInWatchPage() {
        val json = JsonParser.`object`().from(
            """
            {"contents":{"twoColumnWatchNextResults":{"results":{"results":{"contents":[
              {"videoPrimaryInfoRenderer":{}},
              {"itemSectionRenderer":{"contents":[{"continuationItemRenderer":{"continuationEndpoint":
                {"continuationCommand":{"token":"FALSCH"}}}}],"sectionIdentifier":"related-items"}},
              {"itemSectionRenderer":{"contents":[{"continuationItemRenderer":{"continuationEndpoint":
                {"continuationCommand":{"token":"ERSTE"}}}}],"sectionIdentifier":"comment-item-section"}}
            ]}}}}}
            """.trimIndent(),
        )
        assertEquals("ERSTE", CommentSort.initialToken(json))
    }

    @Test
    fun findsNewestTokenInSortMenu() {
        val json = JsonParser.`object`().from(
            """
            {"onResponseReceivedEndpoints":[{"reloadContinuationItemsCommand":{"continuationItems":[
              {"commentsHeaderRenderer":{"countText":{},"sortMenu":{"sortFilterSubMenuRenderer":{"subMenuItems":[
                {"title":"Top-Kommentare","selected":true,"serviceEndpoint":{"continuationCommand":{"token":"TOP"}}},
                {"title":"Neueste zuerst","selected":false,"serviceEndpoint":{"continuationCommand":{"token":"NEU"}}}
              ]}}}},
              {"commentThreadRenderer":{}}
            ]}}]}
            """.trimIndent(),
        )
        assertEquals("NEU", CommentSort.newestToken(json))
    }

    @Test
    fun noMenuNoToken() {
        val json = JsonParser.`object`().from("""{"onResponseReceivedEndpoints":[{"appendContinuationItemsAction":{"continuationItems":[]}}]}""")
        assertNull(CommentSort.newestToken(json))
        assertNull(CommentSort.initialToken(json))
    }
}
