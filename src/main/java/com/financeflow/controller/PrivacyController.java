package com.financeflow.controller;

import tools.jackson.databind.JsonNode;
import com.financeflow.privacy.PrivacyService;
import com.financeflow.privacy.PrivacyService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
public class PrivacyController {
    private final PrivacyService privacy;

    public PrivacyController(PrivacyService privacy) { this.privacy = privacy; }

    public record Confirmation(@NotNull JsonNode confirm) {}
    public record Review(@NotNull Decision decision, LocalDate reviewOn, @NotNull JsonNode version) {
        long expectedVersion() {
            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
                throw new IllegalArgumentException("Informe uma versão inteira não negativa.");
            }
            return version.longValue();
        }
    }

    @GetMapping("/me/export")
    public ResponseEntity<Export> export() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"financeflow.json\"")
                .body(privacy.export());
    }

    @GetMapping("/me/erasure-requests")
    public ResponseEntity<List<Receipt>> requests() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.requests());
    }

    @PostMapping("/me/erasure-requests")
    public ResponseEntity<Receipt> request(@Valid @RequestBody Confirmation body) {
        if (!body.confirm().isBoolean() || !body.confirm().booleanValue()) {
            throw new IllegalArgumentException("Confirme expressamente a solicitação de eliminação.");
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(privacy.requestErasure());
    }

    @GetMapping("/admin/erasure-requests")
    public ResponseEntity<List<ReviewItem>> queue() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.queue());
    }

    @PostMapping("/admin/erasure-requests/{id}/review")
    public ResponseEntity<Receipt> review(@PathVariable UUID id, @Valid @RequestBody Review body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(privacy.review(id, body.decision(), body.reviewOn(), body.expectedVersion()));
    }

    @GetMapping("/admin/retention-review")
    public ResponseEntity<RetentionReview> retentionReview() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.retentionReview());
    }
}
