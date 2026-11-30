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
    void ordersSortedOldestFirstSameDayByReversedFileRow() {
        // Etsy file order: newest first. Same-day IDs deliberately not chronological.
        var orders = new java.util.LinkedHashMap<String, java.util.Map<String, String>>();
        orders.put("4251000000", java.util.Map.of("Sale Date", "12/1/26"));
        orders.put("4249000000", java.util.Map.of("Sale Date", "11/27/26")); // later on 27 Nov
        orders.put("4250286717", java.util.Map.of("Sale Date", "11/27/26")); // earlier on 27 Nov
        orders.put("4248000000", java.util.Map.of("Sale Date", "11/3/26"));
        var items = new java.util.HashMap<String, List<java.util.Map<String, String>>>();
        items.put("4247000000", List.of(java.util.Map.of("Sale Date", "11/21/26"))); // only in items file
        var ids = new java.util.LinkedHashSet<String>(orders.keySet());
        ids.addAll(items.keySet());
        assertEquals(List.of("4248000000", "4247000000", "4250286717", "4249000000", "4251000000"),
                EtsyBoardImportService.sortOldestFirst(ids, orders, items));
    }

    @Test
    void decodesNumericEntities() {
        assertEquals("Pet's Name & Design", EtsyImportFileReader.decode("Pet&#39;s Name &amp; Design"));
        assertEquals("Avery's 60\" x 80\"", EtsyImportFileReader.decode("Avery&#039;s 60&quot; x 80&quot;"));
    }

    @Test
    void variationValueCleanUp() {
        // blank lines around the block dropped, inner blank line kept, CRLF normalized, trailing spaces per line dropped
        assertEquals("Signature Drinks\n\nThe Cashew",
                EtsyBoardImportService.cleanVariationValue("\r\n  \r\nSignature Drinks  \r\n\r\nThe Cashew \n\n"));
        // stray colon from an option named "Custom name :"
        assertEquals("Mrs. Whitmore", EtsyBoardImportService.cleanVariationValue(":Mrs. Whitmore"));
        // zero-width characters removed
        assertEquals("Anna", EtsyBoardImportService.cleanVariationValue("​An‍na﻿"));
    }

    @Test
    void variationValueHtmlKeepsLayoutAndEscapes() {
        assertEquals("The Greens &nbsp;— &nbsp;Light<br>&nbsp; Green &lt;b&gt;",
                EtsyBoardImportService.valueToHtml("The Greens  —  Light\n  Green <b>"));
    }
}
