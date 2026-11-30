package com.gonerp.taskmanager.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtsyBoardImportServiceTest {

    private static List<String> keys(String v) {
        return EtsyBoardImportService.splitVariations(v).stream().map(kv -> kv[0]).toList();
    }

    @Test
    void variationNamesMayContainCommaSpaceAndValuesMayContainColons() {
        var kv = EtsyBoardImportService.splitVariations(
                "Size:4.5 inches,Custom Name:Stetson,Choose Skin Tone, Hair Color & Dress Color:skin tone: medium hair: dark brown dress:4");
        assertEquals(List.of("Size", "Custom Name", "Choose Skin Tone, Hair Color & Dress Color"),
                kv.stream().map(a -> a[0]).toList());
        assertEquals("skin tone: medium hair: dark brown dress:4", kv.get(2)[1]);
    }

    @Test
    void commaSpaceInsideValueIsNotASeparator() {
        var kv = EtsyBoardImportService.splitVariations(
                "Size:4.5 inches,Choose Skin Tone & Hair Color:light skin, blond hair");
        assertEquals(2, kv.size());
        assertEquals("light skin, blond hair", kv.get(1)[1]);
    }

    @Test
    void multiLinePersonalizationStaysInOneValue() {
        var kv = EtsyBoardImportService.splitVariations(
                "Size:4.5 inches,Custom Member Names:Dad: Daniel = white\nMom: Renee = white,Custom Pet Name:Dog: Putt");
        assertEquals(List.of("Size", "Custom Member Names", "Custom Pet Name"), kv.stream().map(a -> a[0]).toList());
        assertEquals("Dad: Daniel = white\nMom: Renee = white", kv.get(1)[1]);
    }

    @Test
    void textWithoutNameIsKept() {
        assertEquals(java.util.Arrays.asList((String) null), keys("just some text"));
        assertTrue(EtsyBoardImportService.splitVariations("").isEmpty());
    }

    @Test
    void usZipLeadingZerosRestored() {
        assertEquals("02721", EtsyBoardImportService.normalizeZip("2721", "United States"));
        assertEquals("2721", EtsyBoardImportService.normalizeZip("2721", "Australia"));
        assertEquals("35178", EtsyBoardImportService.normalizeZip("35178", "United States"));
    }

    @Test
    void saleDateFormattedUnambiguously() {
        assertEquals("27 Nov 2026", EtsyBoardImportService.formatSaleDate("11/27/26"));
        assertEquals("3 Nov 2026", EtsyBoardImportService.formatSaleDate("11/3/2026"));
        assertEquals("garbage", EtsyBoardImportService.formatSaleDate("garbage"));
    }

    @Test
    void decodesNumericEntities() {
        assertEquals("Pet's Name & Design", EtsyImportFileReader.decode("Pet&#39;s Name &amp; Design"));
    }
}
