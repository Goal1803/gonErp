package com.gonerp.taskmanager.controller;

import com.gonerp.common.ApiResponse;
import com.gonerp.taskmanager.dto.EtsyBoardImportResult;
import com.gonerp.taskmanager.service.EtsyBoardImportService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** Etsy Orders + Order Items import straight into a POD_ORDER board. */
@RestController
@RequestMapping("/api/tasks/boards/{boardId}/import-etsy")
@RequiredArgsConstructor
public class EtsyBoardImportController {

    private final EtsyBoardImportService importService;

    @PostMapping
    public ResponseEntity<ApiResponse<EtsyBoardImportResult>> importEtsy(
            @PathVariable Long boardId,
            @RequestParam MultipartFile ordersFile,
            @RequestParam MultipartFile itemsFile) {
        return ResponseEntity.ok(ApiResponse.ok("Import completed",
                importService.importEtsy(boardId, ordersFile, itemsFile)));
    }

    /** Builds the Excel list of skipped orders from the rows the client got back from the import. */
    @PostMapping("/skipped-export")
    public ResponseEntity<byte[]> exportSkipped(
            @PathVariable Long boardId,
            @RequestBody List<EtsyBoardImportResult.SkippedRow> rows) {
        byte[] bytes = importService.exportSkipped(rows);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"etsy-import-skipped-board-" + boardId + ".xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
    }
}
