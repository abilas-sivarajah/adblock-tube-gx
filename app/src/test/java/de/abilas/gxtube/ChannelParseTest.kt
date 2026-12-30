package de.abilas.gxtube

import com.grack.nanojson.JsonParser
import de.abilas.gxtube.data.ChannelMeta
import de.abilas.gxtube.data.ChannelParse
import de.abilas.gxtube.data.ChannelSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Aufbau wie in einer echten Antwort von /browse für den Videos-Tab eines Kanals (gekürzt). */
class ChannelParseTest {

    private fun sortItem(label: String, token: String, selected: Boolean) = """
        {"listItemViewModel":{"title":{"content":"$label"},${if (selected) "\"isSelected\":true," else ""}
          "rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandExecutorCommand":{"commands":[
            {"entityUpdateCommand":{}},
            {"continuationCommand":{"token":"$token","request":"CONTINUATION_REQUEST_TYPE_BROWSE"}}
          ]}}}}}}}
    """

    private val browse = JsonParser.`object`().from(
        """
        {"header":{"pageHeaderRenderer":{"content":{"pageHeaderViewModel":{
            "title":{"dynamicTextViewModel":{"text":{"content":"Linus Tech Tips"}}},
            "metadata":{"contentMetadataViewModel":{"metadataRows":[
              {"metadataParts":[{"text":{"content":"@LinusTechTips"}}]},
              {"metadataParts":[{"text":{"content":"16,9 Mio. Abonnenten"}},{"text":{"content":"8034 Videos"}}]}
            ]}}}}}},
         "contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"richGridRenderer":{
            "contents":[{"richItemRenderer":{"content":{"lockupViewModel":{"metadata":{"lockupMetadataViewModel":{
              "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[
                {"text":{"content":"631.469 Aufrufe"}},{"text":{"content":"vor 14 Stunden"}}]}]}}}}}}}}],
            "header":{"chipBarViewModel":{"chips":[
              {"chipViewModel":{"text":"Neueste","displayType":"CHIP_VIEW_MODEL_DISPLAY_TYPE_DROP_DOWN","tapCommand":
                {"innertubeCommand":{"showSheetCommand":{"panelLoadingStrategy":{"inlineContent":{"sheetViewModel":
                  {"content":{"listViewModel":{"listItems":[
                    ${sortItem("Neueste", "T_NEU", true)},
                    ${sortItem("Beliebt", "T_BELIEBT", false)},
                    ${sortItem("Älteste", "T_ALT", false)}
                  ]}}}}}}}}}},
              {"chipViewModel":{"text":"Nur für Mitglieder","selected":false,"tapCommand":{"innertubeCommand":
                {"continuationCommand":{"token":"T_MITGLIEDER"}}}}}
            ]}}}}}}]}}}
        """.trimIndent(),
    )

    @Test
    fun readsChannelHeaderNotVideoTiles() {
        assertEquals(ChannelMeta("@LinusTechTips", "16,9 Mio. Abonnenten", "8034 Videos"), ChannelParse.meta(browse))
    }

    @Test
    fun readsSortMenuButNotFilterChips() {
        assertEquals(
            listOf(
                ChannelSort("Neueste", "T_NEU", true),
                ChannelSort("Beliebt", "T_BELIEBT", false),
                ChannelSort("Älteste", "T_ALT", false),
            ),
            ChannelParse.sorts(browse),
        )
    }

    @Test
    fun readsPlainChipsOfShortsTab() {
        val shorts = JsonParser.`object`().from(
            """
            {"contents":{"richGridRenderer":{"header":{"chipBarViewModel":{"chips":[
              {"chipViewModel":{"text":"Neueste","selected":true,"tapCommand":{"innertubeCommand":{"continuationCommand":{"token":"N"}}}}},
              {"chipViewModel":{"text":"Beliebt","selected":false,"tapCommand":{"innertubeCommand":{"continuationCommand":{"token":"B"}}}}}
            ]}}}}}
            """.trimIndent(),
        )
        assertEquals(listOf(ChannelSort("Neueste", "N", true), ChannelSort("Beliebt", "B", false)), ChannelParse.sorts(shorts))
    }

    @Test
    fun readsOlderChipRow() {
        val old = JsonParser.`object`().from(
            """
            {"header":{"c4TabbedHeaderRenderer":{"channelHandleText":{"runs":[{"text":"@alt"}]},
               "videosCountText":{"runs":[{"text":"12"},{"text":" Videos"}]}}},
             "contents":{"feedFilterChipBarRenderer":{"contents":[
               {"chipCloudChipRenderer":{"text":{"simpleText":"Neueste"},"isSelected":true,
                 "navigationEndpoint":{"continuationCommand":{"token":"A"}}}},
               {"chipCloudChipRenderer":{"text":{"simpleText":"Beliebt"},
                 "navigationEndpoint":{"continuationCommand":{"token":"B"}}}}]}}}
            """.trimIndent(),
        )
        assertEquals(ChannelMeta("@alt", null, "12 Videos"), ChannelParse.meta(old))
        assertEquals(listOf(ChannelSort("Neueste", "A", true), ChannelSort("Beliebt", "B", false)), ChannelParse.sorts(old))
    }

    @Test
    fun sortedResponseBecomesAppendWithoutChipBar() {
        val text = """
            {"responseContext":{},"onResponseReceivedActions":[
              {"clickTrackingParams":"x","reloadContinuationItemsCommand":{"targetId":"t","continuationItems":[{"chipBarViewModel":{}}]}},
              {"reloadContinuationItemsCommand":{"targetId":"t","continuationItems":[
                {"richItemRenderer":{"content":{}}},{"continuationItemRenderer":{}}]}}]}
        """.trimIndent()
        val out = JsonParser.`object`().from(ChannelParse.sortedAsAppend(text))
        val actions = out.getArray("onResponseReceivedActions")
        assertEquals(1, actions.size)
        val append = actions.getObject(0).getObject("appendContinuationItemsAction")
        assertEquals(2, append.getArray("continuationItems").size)
        assertTrue(append.getArray("continuationItems").getObject(0).has("richItemRenderer"))
        // Unbekanntes bleibt unverändert
        assertEquals("kein json", ChannelParse.sortedAsAppend("kein json"))
    }

    @Test
    fun emptyWhenNothingThere() {
        val none = JsonParser.`object`().from("""{"contents":{}}""")
        assertEquals(ChannelMeta(), ChannelParse.meta(none))
        assertTrue(ChannelParse.sorts(none).isEmpty())
    }

    @Test
    fun shortsViewsAtTheNewPlace() {
        val text = """{"contents":[{"shortsLockupViewModel":{"overlayMetadata":{"primaryText":{"content":"Titel 5 Tricks"},
            "secondRow":{"metadataParts":[{"text":{"content":"177k views"}}]}}}},
            {"shortsLockupViewModel":{"overlayMetadata":{"primaryText":{"content":"Alt"},"secondaryText":{"content":"9 views"}}}}]}"""
        assertTrue(ChannelParse.hidesShortsViews(text))
        val items = JsonParser.`object`().from(ChannelParse.withShortsViews(text)).getArray("contents")
        fun views(i: Int) = items.getObject(i).getObject("shortsLockupViewModel").getObject("overlayMetadata").getObject("secondaryText").getString("content")
        assertEquals("177k views", views(0))
        assertEquals("9 views", views(1))
        // Nichts zu tun: Text bleibt, wie er ist
        assertEquals("{\"a\":1}", ChannelParse.withShortsViews("{\"a\":1}"))
    }

    @Test
    fun headerWithIconsInsteadOfWords() {
        // So kam die Kopfzeile im Dezember 2026: beide Zahlen in einem Text, getrennt nur durch ein Symbol
        fun icon(name: String) = """{"sources":[{"customImageSource":{"youtubeIconSource":{"clientResource":{"icon":"$name"}}}}]}"""
        fun header(content: String, cut: Int?) = JsonParser.`object`().from(
            """{"header":{"pageHeaderRenderer":{"content":{"pageHeaderViewModel":{"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[
              {"text":{"content":"@tagesschau"}},
              {"text":{"content":"$content"${cut?.let { ""","attachmentRuns":[{"startIndex":$it,"length":0,"element":{"type":{"imageType":{"image":${icon("YTICON_OUTLINE_VIDEO_S24")}}}}}]""" }.orEmpty()}},
               "leadingIcon":{"height":12,"width":12,"ytIcon":${icon("YTICON_OUTLINE_PERSON2_S24")}}}
            ]}]}}}}}}}""",
        )
        assertEquals(ChannelMeta("@tagesschau", "2,31 Mio. Abonnenten", "38.618 Videos"), ChannelParse.meta(header("2,31 Mio.38.618", 9)))
        assertEquals(ChannelMeta("@tagesschau", "1 Abonnent", "1 Video"), ChannelParse.meta(header("11", 1)))
        assertEquals(ChannelMeta("@tagesschau", "512 Abonnenten", null), ChannelParse.meta(header("512", null)))
    }
}
