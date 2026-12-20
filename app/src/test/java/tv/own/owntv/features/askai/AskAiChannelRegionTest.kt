package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Names and categories as the onn's provider lists them (20 Dec 2026). */
class AskAiChannelRegionTest {

    @Test
    fun theCategoryPlacesAChannel_beforeItsNameTag() {
        assertEquals("US", AskAiChannelRegion.of("CA | Fresno | NBC KSEE", "USA | Local NBC"))
        assertEquals("US", AskAiChannelRegion.of("Amazon US: ESPN Ocho", "USA | Amazon Prime"))
        assertEquals("AU", AskAiChannelRegion.of("AU: ESPN 2", "AU | Sports"))
        assertEquals("UK", AskAiChannelRegion.of("CNN HD", "UK | News"))
        assertEquals("CA", AskAiChannelRegion.of("CA: TSN 4 FHD", "CA | Sports ⚽"))
        assertEquals("MX", AskAiChannelRegion.of("MX: ESPN", "Mexico"))
        assertEquals("BR", AskAiChannelRegion.of("BRA:  ESPN 2 ᴴᴰ ᴮʳᵃˢᶦˡᵉᶦʳᵃᵒ", "Brazil"))
        assertEquals("DE", AskAiChannelRegion.of("De: Discovery Channel 4K", "Germany - Deutschland"))
        assertEquals(AskAiChannelRegion.ARABIC, AskAiChannelRegion.of("CNN", "AR | OSN"))
        assertEquals("FR", AskAiChannelRegion.of("FR: Discovery HD", "France | Général"))
    }

    @Test
    fun withoutAPlacingCategory_theNameTagDecides() {
        assertEquals("CA", AskAiChannelRegion.of("CA: TSN 2 East 4K", "EN | 4K UHD 🏆"))
        assertEquals("US", AskAiChannelRegion.of("Tubi: FOX LOCAL Chicago", "24/7 | Series"))
        assertEquals("US", AskAiChannelRegion.of("WI | Madison | FOX 47 WMSN", null))
        assertEquals("AR", AskAiChannelRegion.of("ARG: ESPN 2 ᴾᴿᴵᴹᴱᴿᴬ ᴬᴿᴳᴱᴺᵀᴵᴺᴬ", "Live | Sports"))
        assertNull(AskAiChannelRegion.of("Sky Sports News FHD", "EN✦ Sports"))
        assertNull(AskAiChannelRegion.of("ESPN", null))
    }

    @Test
    fun aCountryTheCustomerNames_isTakenOutOfTheChannelName() {
        assertEquals(AskAiChannelRegion.Asked("UK", "ESPN"), AskAiChannelRegion.asked("UK ESPN"))
        assertEquals(AskAiChannelRegion.Asked("UK", "ESPN"), AskAiChannelRegion.asked("ESPN UK"))
        assertEquals(AskAiChannelRegion.Asked("CA", "TSN"), AskAiChannelRegion.asked("Canadian TSN"))
        assertEquals(AskAiChannelRegion.Asked("AU", "ESPN"), AskAiChannelRegion.asked("ESPN from Australia"))
        assertEquals(AskAiChannelRegion.Asked("MX", "ESPN"), AskAiChannelRegion.asked("ESPN de México"))
        assertEquals(AskAiChannelRegion.Asked("UK", "Sky Sports"), AskAiChannelRegion.asked("Sky Sports du Royaume-Uni"))
        assertEquals(AskAiChannelRegion.Asked("US", "CNN"), AskAiChannelRegion.asked("American CNN"))
        assertEquals(AskAiChannelRegion.Asked(null, "ESPN"), AskAiChannelRegion.asked("ESPN"))
        // "us" in a sentence is not a country
        assertEquals(AskAiChannelRegion.Asked(null, "show us espn"), AskAiChannelRegion.asked("show us espn"))
    }

    @Test
    fun spokenNamesAndQuality() {
        assertEquals("ESPN 2", AskAiChannelRegion.spokenName("AU: ESPN 2"))
        assertEquals("ESPN 2", AskAiChannelRegion.spokenName("BRA:  ESPN 2 ᴴᴰ ᴮʳᵃˢᶦˡᵉᶦʳᵃᵒ"))
        assertEquals("TSN 4", AskAiChannelRegion.spokenName("CA: TSN 4 FHD"))
        assertEquals("NBC 8 KAIT", AskAiChannelRegion.spokenName("AR | Jonesboro | NBC 8 KAIT"))
        assertEquals("FHD", AskAiChannelRegion.quality("CA: TSN 4 FHD", "CA | Sports"))
        assertEquals("4K", AskAiChannelRegion.quality("NL: ESPN UHD", "Netherlands"))
        assertEquals("HD", AskAiChannelRegion.quality("BRA: ESPN EXTRA ᴴᴰ", "Brazil"))
        assertEquals("SD", AskAiChannelRegion.quality("CNN", "UK | Low bandwidth SD"))
        assertNull(AskAiChannelRegion.quality("AU: ESPN 1", "AU | Sports"))
    }

    @Test
    fun eventFeedsAndEmptySlots() {
        assertEquals(AskAiChannelRegion.Kind.EMPTY_SLOT, AskAiChannelRegion.kind("ESPN+ 110: NO EVENT"))
        assertEquals(AskAiChannelRegion.Kind.EVENT, AskAiChannelRegion.kind("ESPN+ 13: Chicago Blackhawks vs. Ottawa Senators @ Dec 18 1:00PM ET"))
        assertEquals(AskAiChannelRegion.Kind.CHANNEL, AskAiChannelRegion.kind("US: ESPN 2"))
    }

    private fun row(title: String, match: Int, region: String?, quality: String? = null, kind: AskAiChannelRegion.Kind = AskAiChannelRegion.Kind.CHANNEL) =
        AskAiChannelOrder.Row(
            AskAiCard(key = "live:$title:$region:$quality", type = AskAiMediaType.LIVE, id = title.hashCode().toLong(), title = title, region = region, quality = quality),
            match, region, quality, kind, AskAiTitles.signature(AskAiChannelRegion.spokenName(title)).length,
        )

    @Test
    fun unitedStatesFirstByDefault_thenUnplaced_thenOtherCountries() {
        val rows = listOf(
            row("AU: ESPN 1", 1, "AU"),
            row("ESPN+ 110: NO EVENT", 1, "US", kind = AskAiChannelRegion.Kind.EMPTY_SLOT),
            row("ESPN 2", 1, null),
            row("US: ESPN", 0, "US", "FHD"),
            row("US: ESPN", 0, "US", "SD"),
            row("MX: ESPN", 0, "MX"),
            row("Radio: ESPN Radio", 2, "US"),
        )
        val titles = AskAiChannelOrder.sort(rows, "US").map { "${it.card.title}/${it.quality}" }
        assertEquals(
            listOf("US: ESPN/FHD", "US: ESPN/SD", "ESPN+ 110: NO EVENT/null", "ESPN 2/null", "MX: ESPN/null", "AU: ESPN 1/null", "Radio: ESPN Radio/null"),
            titles,
        )
    }

    @Test
    fun anAskedCountryComesFirst_andNoPreferenceKeepsMatchOrder() {
        val rows = listOf(row("US: ESPN", 0, "US"), row("AU: ESPN 1", 1, "AU"), row("AU: ESPN 2", 1, "AU"))
        assertEquals(listOf("AU: ESPN 1", "AU: ESPN 2", "US: ESPN"), AskAiChannelOrder.sort(rows, "AU").map { it.card.title })
        assertEquals(listOf("US: ESPN", "AU: ESPN 1", "AU: ESPN 2"), AskAiChannelOrder.sort(rows, null).map { it.card.title })
    }

    @Test
    fun atMostTwoCopiesOfOneChannelFromOneCountry() {
        val rows = listOf(row("US: ESPN FHD", 0, "US", "FHD"), row("US: ESPN HD", 0, "US", "HD"), row("US: ESPN SD", 0, "US", "SD"), row("US: ESPN 2", 1, "US"))
        assertEquals(listOf("US: ESPN FHD", "US: ESPN HD", "US: ESPN 2"), AskAiChannelOrder.pick(rows, "US", 6).map { it.title })
    }
}
