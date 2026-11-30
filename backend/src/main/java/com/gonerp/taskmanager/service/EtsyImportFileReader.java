package com.gonerp.taskmanager.service;

import com.gonerp.ecommerce.parser.EtsyOrderParser;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads an Etsy "Sold Orders" / "Sold Order Items" export into header→value
 * rows. Accepts the original CSV from Etsy, and also .xlsx (the same export
 * re-saved through Excel) so staff are not blocked when that is all they have.
 */
@Component
@RequiredArgsConstructor
public class EtsyImportFileReader {

    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(\\d{1,6});");

    private final EtsyOrderParser etsyOrderParser;

    public List<Map<String, String>> read(MultipartFile file) throws IOException {
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        List<Map<String, String>> raw;
        try (InputStream in = file.getInputStream()) {
            raw = (name.endsWith(".xlsx") || name.endsWith(".xls")) ? readWorkbook(in) : etsyOrderParser.parseOrders(in);
        }
        // Normalize: strip UTF-8 BOM from header names, decode leftover HTML entities in values.
        List<Map<String, String>> rows = new ArrayList<>(raw.size());
        for (Map<String, String> r : raw) {
            Map<String, String> row = new LinkedHashMap<>();
            r.forEach((k, v) -> row.put(k == null ? "" : k.replace("﻿", "").trim(), decode(v)));
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, String>> readWorkbook(InputStream in) throws IOException {
        List<Map<String, String>> rows = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter(Locale.US);
            List<String> headers = null;
            for (Row r : sheet) {
                int last = Math.max(r.getLastCellNum(), 0);
                List<String> cells = new ArrayList<>(last);
                for (int i = 0; i < last; i++) {
                    Cell c = r.getCell(i, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                    cells.add(c == null ? "" : fmt.formatCellValue(c).trim());
                }
                if (headers == null) {
                    if (cells.stream().allMatch(String::isBlank)) continue;
                    headers = cells;
                    continue;
                }
                if (cells.stream().allMatch(String::isBlank)) continue;
                Map<String, String> row = new LinkedHashMap<>();
                for (int i = 0; i < headers.size(); i++) {
                    row.put(headers.get(i), i < cells.size() ? cells.get(i) : "");
                }
                rows.add(row);
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Cannot read Excel file: " + e.getMessage(), e);
        }
        return rows;
    }

    static String decode(String v) {
        if (v == null || v.indexOf('&') < 0) return v;
        String s = v.replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">");
        Matcher m = NUMERIC_ENTITY.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int cp = Integer.parseInt(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : m.group()));
        }
        m.appendTail(sb);
        return sb.toString().replace("&amp;", "&");
    }
}
