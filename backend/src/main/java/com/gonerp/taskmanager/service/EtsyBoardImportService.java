package com.gonerp.taskmanager.service;

import com.gonerp.taskmanager.dto.CardSummaryResponse;
import com.gonerp.taskmanager.dto.EtsyBoardImportResult;
import com.gonerp.taskmanager.dto.EtsyBoardImportResult.CreatedRow;
import com.gonerp.taskmanager.dto.EtsyBoardImportResult.SkippedRow;
import com.gonerp.taskmanager.model.*;
import com.gonerp.taskmanager.model.enums.BoardType;
import com.gonerp.taskmanager.model.enums.CardStatus;
import com.gonerp.taskmanager.repository.*;
import com.gonerp.taskmanager.websocket.BoardEventPublisher;
import com.gonerp.usermanager.model.User;
import com.gonerp.usermanager.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Imports an Etsy "Sold Orders" + "Sold Order Items" export straight into a
 * POD_ORDER board — one card per order in the Draft column — without going
 * through the E-commerce store module.
 *
 * An order is skipped when any card on any POD_ORDER board of the same
 * organization (archived cards included) already has the order ID in its
 * name, so staff can prefix/suffix extra text on card names freely.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EtsyBoardImportService {

    static final String DRAFT_COLUMN = "Draft";
    static final String IMPORT_LABEL = "CSV Imported";
    private static final String IMPORT_LABEL_COLOR = "#00838F";
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d+");
    // A variation name: starts with a letter, no colon/newline, reasonable length.
    private static final Pattern VARIATION_KEY = Pattern.compile("^[A-Za-z][^:\\n]{0,80}$");
    private static final Pattern COMMA_NO_SPACE = Pattern.compile(",\\S");

    private final BoardRepository boardRepository;
    private final BoardColumnRepository boardColumnRepository;
    private final BoardMemberRepository boardMemberRepository;
    private final CardRepository cardRepository;
    private final CardMemberRepository cardMemberRepository;
    private final CardActivityRepository cardActivityRepository;
    private final CardLabelRepository cardLabelRepository;
    private final UserRepository userRepository;
    private final BoardEventPublisher eventPublisher;
    private final EtsyImportFileReader fileReader;
    private final PlatformTransactionManager transactionManager;

    private record ExistingCard(Long cardId, String cardName, boolean archived,
                                String columnTitle, Long boardId, String boardName) {}

    public EtsyBoardImportResult importEtsy(Long boardId, MultipartFile ordersFile, MultipartFile itemsFile) {
        if (ordersFile == null || ordersFile.isEmpty() || itemsFile == null || itemsFile.isEmpty()) {
            throw new IllegalArgumentException("Both the Etsy Sold Orders file and the Sold Order Items file are required");
        }
        Board board = boardRepository.findById(boardId)
                .orElseThrow(() -> new EntityNotFoundException("Board not found: " + boardId));
        if (board.getBoardType() != BoardType.POD_ORDER) {
            throw new IllegalArgumentException("Etsy import is only available on POD Order boards");
        }
        User currentUser = getCurrentUser();
        checkBoardAccess(board, currentUser);

        BoardColumn draft = boardColumnRepository.findByBoardIdOrderByPositionAsc(boardId).stream()
                .filter(c -> DRAFT_COLUMN.equalsIgnoreCase(c.getTitle().trim()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("This board has no \"Draft\" column"));

        List<Map<String, String>> orderRows;
        List<Map<String, String>> itemRows;
        try {
            orderRows = fileReader.read(ordersFile);
            itemRows = fileReader.read(itemsFile);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read file: " + e.getMessage(), e);
        }
        validateFiles(orderRows, itemRows);

        // Group by Order ID, keeping file order (orders file first).
        Map<String, Map<String, String>> ordersById = new LinkedHashMap<>();
        for (Map<String, String> r : orderRows) {
            String id = val(r, "Order ID");
            if (id != null) ordersById.putIfAbsent(id, r);
        }
        Map<String, List<Map<String, String>>> itemsById = new LinkedHashMap<>();
        for (Map<String, String> r : itemRows) {
            String id = val(r, "Order ID");
            if (id != null) itemsById.computeIfAbsent(id, k -> new ArrayList<>()).add(r);
        }
        Set<String> idSet = new LinkedHashSet<>(ordersById.keySet());
        idSet.addAll(itemsById.keySet());
        // Oldest order first, so the newest order ends up on top of the Draft column.
        List<String> allIds = sortOldestFirst(idSet, ordersById, itemsById);

        Map<String, ExistingCard> existing = buildExistingIndex(board);

        EtsyBoardImportResult result = EtsyBoardImportResult.builder()
                .totalOrders(allIds.size())
                .columnTitle(draft.getTitle())
                .build();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CardLabel[] importLabel = {null}; // resolved/created on the first card actually created

        for (String orderId : allIds) {
            Map<String, String> order = ordersById.get(orderId);
            List<Map<String, String>> items = itemsById.getOrDefault(orderId, List.of());
            String customer = firstNonBlank(val(order, "Full Name"), items.isEmpty() ? null : val(items.get(0), "Ship Name"));
            String saleDate = firstNonBlank(val(order, "Sale Date"), items.isEmpty() ? null : val(items.get(0), "Sale Date"));
            String sku = joinSkus(order, items);

            SkippedRow.SkippedRowBuilder skip = SkippedRow.builder()
                    .orderId(orderId).customerName(customer).saleDate(saleDate).sku(sku);

            ExistingCard ex = existing.get(orderId);
            if (ex != null) {
                result.getSkipped().add(skip.reasonCode("ALREADY_EXISTS")
                        .reason("Card already exists: \"" + ex.cardName() + "\" — " + ex.boardName()
                                + " / " + ex.columnTitle() + (ex.archived() ? " (archived)" : ""))
                        .existingCardId(ex.cardId()).existingCardName(ex.cardName())
                        .existingBoardId(ex.boardId()).existingBoardName(ex.boardName())
                        .existingColumn(ex.columnTitle()).existingArchived(ex.archived())
                        .build());
                continue;
            }
            if (order == null) {
                result.getSkipped().add(skip.reasonCode("MISSING_IN_ORDERS_FILE")
                        .reason("Order ID is in the Order Items file but not in the Sold Orders file").build());
                continue;
            }
            if (items.isEmpty()) {
                result.getSkipped().add(skip.reasonCode("MISSING_IN_ITEMS_FILE")
                        .reason("Order ID is in the Sold Orders file but has no rows in the Order Items file").build());
                continue;
            }

            try {
                // Each new card goes to the top of Draft (position 1); existing cards shift down.
                Card card = tx.execute(status -> {
                    if (importLabel[0] == null) importLabel[0] = findOrCreateImportLabel(board);
                    cardRepository.shiftPositionsFrom(draft.getId(), 1, 1);
                    return createCard(draft, currentUser, orderId, order, items, sku, 1, importLabel[0]);
                });
                existing.put(orderId, new ExistingCard(card.getId(), card.getName(), false,
                        draft.getTitle(), board.getId(), board.getName()));
                result.getCreated().add(CreatedRow.builder()
                        .orderId(orderId).cardId(card.getId()).customerName(customer)
                        .saleDate(saleDate).sku(sku).itemCount(items.size()).build());
                eventPublisher.publish(board.getId(), "CARD_CREATED", card.getId(), draft.getId(),
                        currentUser.getUserName(), CardSummaryResponse.from(card));
            } catch (Exception e) {
                importLabel[0] = null; // a rolled-back tx may have discarded a just-created label
                log.warn("Etsy board import: failed to create card for order {}: {}", orderId, e.getMessage());
                result.getSkipped().add(skip.reasonCode("ERROR")
                        .reason("Error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()))
                        .build());
            }
        }

        result.setCreatedCount(result.getCreated().size());
        result.setErrorCount((int) result.getSkipped().stream().filter(s -> "ERROR".equals(s.getReasonCode())).count());
        result.setSkippedCount(result.getSkipped().size() - result.getErrorCount());
        log.info("Etsy board import into board {} by {}: {} orders, {} created, {} skipped, {} errors",
                boardId, currentUser.getUserName(), result.getTotalOrders(), result.getCreatedCount(),
                result.getSkippedCount(), result.getErrorCount());
        return result;
    }

    /**
     * Sorts order IDs oldest first. Etsy's Sale Date has no time of day, so
     * orders of the same day are ordered by their row in the Sold Orders file:
     * Etsy lists orders newest-first (by its internal order time), so a row
     * further down is older. Order IDs are NOT reliably chronological (checked
     * on real exports) and are only the last tie-breaker. Orders without a
     * parseable date go last.
     */
    static List<String> sortOldestFirst(Collection<String> ids,
                                        Map<String, Map<String, String>> ordersById,
                                        Map<String, List<Map<String, String>>> itemsById) {
        Map<String, java.time.LocalDate> dates = new HashMap<>();
        Map<String, Integer> fileRow = new HashMap<>();
        int row = 0;
        for (String id : ordersById.keySet()) fileRow.put(id, row++); // ordersById keeps file order
        for (String id : ids) {
            List<Map<String, String>> items = itemsById.getOrDefault(id, List.of());
            String raw = firstNonBlank(val(ordersById.get(id), "Sale Date"),
                    items.isEmpty() ? null : val(items.get(0), "Sale Date"));
            dates.put(id, parseSaleDate(raw));
        }
        Comparator<String> byDate = Comparator.comparing(dates::get,
                Comparator.nullsLast(Comparator.naturalOrder()));
        Comparator<String> byFileRowDesc = Comparator.comparing(fileRow::get,
                Comparator.nullsLast(Comparator.<Integer>reverseOrder()));
        Comparator<String> byId = Comparator.comparing((String id) -> id.matches("\\d{1,18}") ? Long.parseLong(id) : Long.MAX_VALUE)
                .thenComparing(Comparator.naturalOrder());
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort(byDate.thenComparing(byFileRowDesc).thenComparing(byId));
        return sorted;
    }

    // ===================== card creation =====================

    /** The board's "CSV Imported" label (matched case-insensitively), created if missing. */
    private CardLabel findOrCreateImportLabel(Board board) {
        return cardLabelRepository.findByBoardId(board.getId()).stream()
                .filter(l -> l.getName() != null && IMPORT_LABEL.equalsIgnoreCase(l.getName().trim()))
                .findFirst()
                .orElseGet(() -> cardLabelRepository.save(CardLabel.builder()
                        .name(IMPORT_LABEL).color(IMPORT_LABEL_COLOR).textColor("#ffffff").board(board).build()));
    }

    private Card createCard(BoardColumn draft, User currentUser, String orderId,
                            Map<String, String> order, List<Map<String, String>> items, String sku, int position,
                            CardLabel label) {
        Card card = Card.builder()
                .name(orderId)
                .description(buildDescription(order, items))
                .sku(sku)
                .status(CardStatus.OPEN)
                .stage(draft.getTitle())
                .position(position)
                .column(draft)
                .build();
        card.getLabels().add(label);
        card = cardRepository.save(card);
        card.getMembers().add(cardMemberRepository.save(CardMember.builder().card(card).user(currentUser).build()));
        cardActivityRepository.save(CardActivity.builder()
                .action(currentUser.getUserName() + " created this card (Etsy import)")
                .card(card).actor(currentUser).build());
        return card;
    }

    String buildDescription(Map<String, String> order, List<Map<String, String>> items) {
        StringBuilder d = new StringBuilder();
        String saleDate = formatSaleDate(firstNonBlank(val(order, "Sale Date"),
                items.isEmpty() ? null : val(items.get(0), "Sale Date")));
        if (saleDate != null) d.append("<b>Order date:</b> ").append(esc(saleDate)).append("<br><br>");
        boolean multi = items.size() > 1;
        for (int i = 0; i < items.size(); i++) {
            Map<String, String> it = items.get(i);
            String qty = val(it, "Quantity");
            boolean qtyGt1 = qty != null && !"1".equals(qty);
            if (multi) {
                d.append("<b>Item ").append(i + 1).append(qtyGt1 ? " (x" + esc(qty) + ")" : "").append("</b><br>");
            } else if (qtyGt1) {
                d.append("<b>Quantity:</b> ").append(esc(qty)).append("<br>");
            }
            String itemSku = val(it, "SKU");
            if (itemSku != null) d.append("<b>SKU:</b> ").append(esc(itemSku)).append("<br>");
            for (String[] kv : splitVariations(val(it, "Variations"))) {
                String key = kv[0];
                String value = cleanVariationValue(kv[1]);
                if (value.isEmpty()) continue;
                String html = valueToHtml(value);
                if (key == null) {
                    d.append(html).append("<br>");
                } else if (value.contains("\n")) {
                    d.append("<b>").append(esc(key)).append(":</b><br>").append(html).append("<br>");
                } else {
                    d.append("<b>").append(esc(key)).append(":</b> ").append(html).append("<br>");
                }
            }
            d.append("<br>");
        }

        // Customer block. Etsy's exports carry no buyer e-mail; show one only if a column has it.
        Map<String, String> first = items.isEmpty() ? Map.of() : items.get(0);
        String name = firstNonBlank(val(order, "Full Name"), val(first, "Ship Name"));
        String email = firstNonBlank(val(order, "Buyer Email"), val(order, "Email"), val(first, "Buyer Email"));
        String street1 = firstNonBlank(val(order, "Street 1"), val(first, "Ship Address1"));
        String street2 = firstNonBlank(val(order, "Street 2"), val(first, "Ship Address2"));
        String city = firstNonBlank(val(order, "Ship City"), val(first, "Ship City"));
        String state = firstNonBlank(val(order, "Ship State"), val(first, "Ship State"));
        String country = firstNonBlank(val(order, "Ship Country"), val(first, "Ship Country"));
        String zip = normalizeZip(firstNonBlank(val(order, "Ship Zipcode"), val(first, "Ship Zipcode")), country);

        d.append("<b>Customer:</b> ").append(esc(nz(name))).append("<br>");
        if (email != null) d.append("<b>Email:</b> ").append(esc(email)).append("<br>");
        d.append("<b>Address:</b><br>");
        if (street1 != null) d.append(esc(street1)).append("<br>");
        if (street2 != null) d.append(esc(street2)).append("<br>");
        String cityLine = String.join(" ", List.of(
                (city == null ? "" : city) + (state == null ? "" : ", " + state),
                zip == null ? "" : zip)).trim();
        if (cityLine.startsWith(",")) cityLine = cityLine.substring(1).trim();
        if (!cityLine.isEmpty()) d.append(esc(cityLine)).append("<br>");
        if (country != null) d.append(esc(country)).append("<br>");
        return d.toString();
    }

    /**
     * Splits Etsy's Variations cell into [name, value] pairs.
     * Etsy joins variations with a bare "," (no space) as "Name:Value,Name:Value"
     * but names may themselves contain ", " ("Choose Skin Tone, Hair Color & Dress
     * Color") and values may contain ":" or newlines. So a comma is a separator
     * only if it is NOT followed by whitespace and the text up to the next colon
     * looks like a variation name. A null name means free text without a name.
     */
    static List<String[]> splitVariations(String v) {
        List<String[]> out = new ArrayList<>();
        if (v == null || v.isBlank()) return out;
        int n = v.length();
        int start = 0;
        while (start < n) {
            int colon = v.indexOf(':', start);
            if (colon < 0) {
                out.add(new String[]{null, v.substring(start)});
                break;
            }
            String key = v.substring(start, colon).trim();
            int sep = -1;
            int j = colon + 1;
            while (true) {
                int k = v.indexOf(',', j);
                if (k < 0) break;
                if (k + 1 < n && !Character.isWhitespace(v.charAt(k + 1))) {
                    int nextColon = v.indexOf(':', k + 1);
                    if (nextColon > 0) {
                        String seg = v.substring(k + 1, nextColon);
                        if (VARIATION_KEY.matcher(seg).matches() && !COMMA_NO_SPACE.matcher(seg).find()) {
                            sep = k;
                            break;
                        }
                    }
                }
                j = k + 1;
            }
            String value = sep < 0 ? v.substring(colon + 1) : v.substring(colon + 1, sep);
            out.add(new String[]{key.isEmpty() ? null : key, value});
            if (sep < 0) break;
            start = sep + 1;
        }
        return out;
    }

    /**
     * Same clean-up the E-commerce importer applies to option/personalization
     * values (blank lines around the block removed, inner line breaks kept),
     * plus: CR/LF normalized, zero-width characters dropped, trailing spaces
     * per line dropped, and a stray leading ":" removed (option names typed as
     * "Custom name :" produce "Custom name ::Value").
     */
    static String cleanVariationValue(String raw) {
        if (raw == null) return "";
        String v = raw.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\u200B\u200C\u200D\uFEFF]", "")
                .replaceAll("[ \t\u00A0]+\n", "\n")
                .replaceAll("^\\s*\\n", "")
                .replaceAll("\\n\\s*$", "")
                .trim();
        return v.replaceFirst("^:+\\s*", "");
    }

    /**
     * Escapes a value for the card description and keeps its layout the way the
     * E-commerce order page shows it in a {@code <pre>}: line breaks → {@code <br>},
     * runs of spaces and tabs kept (HTML would otherwise collapse them).
     */
    static String valueToHtml(String value) {
        String h = esc(value).replace("\t", "    ");
        h = h.replaceAll("(?m)^ ", "&nbsp;");      // leading space of a line
        h = h.replace("  ", " &nbsp;");            // runs of spaces
        h = h.replace("  ", " &nbsp;");            // (odd-length runs)
        return h.replace("\n", "<br>");
    }

    // ===================== duplicate detection =====================

    /**
     * Every digit run in every card name on the organization's POD_ORDER boards
     * (plus this board) → that card. An order counts as existing when its ID
     * appears as a whole number anywhere in a card name ("#4250286717 - Anna").
     */
    private Map<String, ExistingCard> buildExistingIndex(Board board) {
        Set<Long> boardIds = new LinkedHashSet<>();
        boardIds.add(board.getId());
        if (board.getOrganization() != null) {
            boardRepository.findByOrganizationIdAndBoardType(board.getOrganization().getId(), BoardType.POD_ORDER)
                    .forEach(b -> boardIds.add(b.getId()));
        }
        Map<String, ExistingCard> index = new HashMap<>();
        for (Object[] r : cardRepository.findNameIndexByBoardIds(new ArrayList<>(boardIds))) {
            String name = (String) r[1];
            if (name == null) continue;
            ExistingCard ec = new ExistingCard((Long) r[0], name, Boolean.TRUE.equals(r[2]),
                    (String) r[3], (Long) r[4], (String) r[5]);
            Matcher m = DIGIT_RUN.matcher(name);
            while (m.find()) {
                // Prefer a live card over an archived one when both mention the order.
                index.merge(m.group(), ec, (a, b) -> a.archived() && !b.archived() ? b : a);
            }
        }
        return index;
    }

    // ===================== skipped export =====================

    public byte[] exportSkipped(List<SkippedRow> rows) {
        String[] headers = {"Order ID", "Sale Date", "Customer", "SKU", "Reason",
                "Existing Card", "Existing Board", "Existing Column", "Archived"};
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Skipped orders");
            CellStyle bold = wb.createCellStyle();
            Font font = wb.createFont();
            font.setBold(true);
            bold.setFont(font);
            Row h = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                Cell c = h.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(bold);
            }
            int r = 1;
            for (SkippedRow s : rows == null ? List.<SkippedRow>of() : rows) {
                Row row = sheet.createRow(r++);
                String[] vals = {s.getOrderId(), s.getSaleDate(), s.getCustomerName(), s.getSku(), s.getReason(),
                        s.getExistingCardName(), s.getExistingBoardName(), s.getExistingColumn(),
                        s.getExistingArchived() == null ? "" : (s.getExistingArchived() ? "Yes" : "No")};
                for (int i = 0; i < vals.length; i++) row.createCell(i).setCellValue(nz(vals[i]));
            }
            int[] widths = {14, 12, 24, 24, 70, 28, 22, 18, 9};
            for (int i = 0; i < widths.length; i++) sheet.setColumnWidth(i, widths[i] * 256);
            sheet.createFreezePane(0, 1);
            if (r > 1) sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(0, r - 1, 0, headers.length - 1));
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to build Excel file", e);
        }
    }

    // ===================== helpers =====================

    private void validateFiles(List<Map<String, String>> orderRows, List<Map<String, String>> itemRows) {
        if (orderRows.isEmpty()) throw new IllegalArgumentException("The Sold Orders file has no data rows");
        if (itemRows.isEmpty()) throw new IllegalArgumentException("The Order Items file has no data rows");
        Set<String> oh = orderRows.get(0).keySet();
        Set<String> ih = itemRows.get(0).keySet();
        boolean ordersLooksLikeItems = oh.contains("Variations") || oh.contains("Transaction ID");
        boolean itemsLooksLikeOrders = !ih.contains("Variations") && ih.contains("Full Name");
        if (ordersLooksLikeItems && itemsLooksLikeOrders) {
            throw new IllegalArgumentException("The two files look swapped — pick EtsySoldOrders… as Orders and EtsySoldOrderItems… as Order Items");
        }
        if (!oh.contains("Order ID") || ordersLooksLikeItems) {
            throw new IllegalArgumentException("The Orders file is not an Etsy Sold Orders export (needs Order ID, Full Name…)");
        }
        if (!ih.contains("Order ID") || !ih.contains("Variations")) {
            throw new IllegalArgumentException("The Order Items file is not an Etsy Sold Order Items export (needs Order ID, Variations…)");
        }
    }

    private String joinSkus(Map<String, String> order, List<Map<String, String>> items) {
        LinkedHashSet<String> skus = new LinkedHashSet<>();
        for (Map<String, String> it : items) {
            String s = val(it, "SKU");
            if (s != null) skus.add(s);
        }
        if (skus.isEmpty() && val(order, "SKU") != null) {
            for (String s : val(order, "SKU").split(",")) if (!s.isBlank()) skus.add(s.trim());
        }
        if (skus.isEmpty()) return null;
        String joined = String.join(", ", skus);
        return joined.length() > 500 ? joined.substring(0, 500) : joined;
    }

    /**
     * Etsy's Sale Date is US-style MM/DD/YY ("11/27/26"); show it unambiguously
     * as "27 Nov 2026". Anything unparseable is shown as-is.
     */
    static String formatSaleDate(String raw) {
        if (raw == null) return null;
        java.time.LocalDate d = parseSaleDate(raw);
        return d == null ? raw : d.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US));
    }

    static java.time.LocalDate parseSaleDate(String raw) {
        if (raw == null) return null;
        for (String pattern : List.of("M/d/yy", "M/d/yyyy", "yyyy-MM-dd")) {
            try {
                return java.time.LocalDate.parse(raw.trim(), java.time.format.DateTimeFormatter.ofPattern(pattern, Locale.US));
            } catch (java.time.format.DateTimeParseException ignored) {
                // try next pattern
            }
        }
        return null;
    }

    /** US ZIPs lose leading zeros when the export passes through Excel (02721 → 2721). */
    static String normalizeZip(String zip, String country) {
        if (zip == null) return null;
        boolean us = country != null && (country.equalsIgnoreCase("United States") || country.equalsIgnoreCase("US") || country.equalsIgnoreCase("USA"));
        if (us && zip.matches("\\d{3,4}")) return "0".repeat(5 - zip.length()) + zip;
        return zip;
    }

    static String val(Map<String, String> row, String key) {
        if (row == null) return null;
        String v = row.get(key);
        if (v == null) return null;
        v = v.trim();
        return v.isEmpty() ? null : v;
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return null;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private User getCurrentUser() {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        return userRepository.findByUserName(username)
                .orElseThrow(() -> new RuntimeException("Current user not found"));
    }

    private void checkBoardAccess(Board board, User user) {
        boolean admin = SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN") || a.getAuthority().equals("ROLE_SUPER_ADMIN"));
        if (admin) return;
        if (!board.getOwner().getId().equals(user.getId())
                && !boardMemberRepository.existsByBoardIdAndUserId(board.getId(), user.getId())) {
            throw new AccessDeniedException("You do not have access to this board");
        }
    }
}
