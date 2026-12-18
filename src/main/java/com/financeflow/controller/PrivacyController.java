package com.financeflow.controller;

import tools.jackson.databind.JsonNode;
import com.financeflow.privacy.PrivacyService;
import com.financeflow.privacy.PrivacyService.*;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

@RestController
public class PrivacyController {
    private final PrivacyService privacy;

    public PrivacyController(PrivacyService privacy) { this.privacy = privacy; }

    public record Confirmation(@NotNull JsonNode confirm) {}
    public record Review(@NotNull Decision decision, JsonNode reviewOn, @NotNull JsonNode version) {
        LocalDate reviewDate() {
            if (reviewOn == null || reviewOn.isNull()) return null;
            String invalid = "Informe a data de revisão no formato AAAA-MM-DD.";
            if (!reviewOn.isString() || !reviewOn.stringValue().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw new IllegalArgumentException(invalid);
            }
            try {
                return LocalDate.parse(reviewOn.stringValue());
            } catch (DateTimeParseException exception) {
                throw new IllegalArgumentException(invalid);
            }
        }

        long expectedVersion() {
            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
                throw new IllegalArgumentException("Informe uma versão inteira não negativa.");
            }
            return version.longValue();
        }
    }

    @GetMapping(value = "/me/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public void export(HttpServletResponse response) throws IOException {
        privacy.export(() -> {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"financeflow.json\"");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            return response.getOutputStream();
        });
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
    public ResponseEntity<List<ReviewItem>> queue(@RequestParam MultiValueMap<String, String> params) {
        String status = parameter(params, "status", null);
        Status filter;
        try {
            filter = status == null ? null : Status.valueOf(status);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Informe uma situação válida para o pedido.");
        }
        boolean due = switch (parameter(params, "due", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Informe true ou false em due.");
        };
        // Keep the complete list for callers that do not request filtering or pagination.
        return list(privacy.queue(filter, due, params.isEmpty() ? null : page(params)));
    }

    @GetMapping("/me/erasure-requests/{id}/history")
    public ResponseEntity<List<ReviewEvent>> ownHistory(@PathVariable UUID id,
            @RequestParam MultiValueMap<String, String> params) {
        return list(privacy.ownHistory(id, page(params)));
    }

    @GetMapping("/admin/erasure-requests/{id}/history")
    public ResponseEntity<List<ReviewEvent>> adminHistory(@PathVariable UUID id,
            @RequestParam MultiValueMap<String, String> params) {
        return list(privacy.adminHistory(id, page(params)));
    }

    private static <T> ResponseEntity<List<T>> list(Result<T> result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Has-More", Boolean.toString(result.hasMore())).body(result.items());
    }

    private static Page page(MultiValueMap<String, String> params) {
        return new Page(number(params, "page", "0"), number(params, "size", "50"));
    }

    private static int number(MultiValueMap<String, String> params, String name, String fallback) {
        String value = parameter(params, name, fallback);
        if (!value.matches("[0-9]{1,10}") || Long.parseLong(value) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Informe um inteiro não negativo em " + name + ".");
        }
        return Integer.parseInt(value);
    }

    private static String parameter(MultiValueMap<String, String> params, String name, String fallback) {
        var values = params.get(name);
        if (values == null) return fallback;
        if (values.size() != 1 || values.get(0) == null) {
            throw new IllegalArgumentException("Informe um único valor em " + name + ".");
        }
        return values.get(0);
    }

    @PostMapping("/admin/erasure-requests/{id}/review")
    public ResponseEntity<Receipt> review(@PathVariable UUID id, @Valid @RequestBody Review body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(privacy.review(id, body.decision(), body.reviewDate(), body.expectedVersion()));
    }

    @GetMapping("/admin/retention-review")
    public ResponseEntity<RetentionReview> retentionReview() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.retentionReview());
    }
}
