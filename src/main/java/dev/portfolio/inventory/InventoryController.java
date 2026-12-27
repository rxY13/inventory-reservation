package dev.portfolio.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class InventoryController {
    private final InventoryService service;

    InventoryController(InventoryService service) {
        this.service = service;
    }

    // Keep the JSON token type until validation: 123 must not silently become SKU "123".
    record Hold(JsonNode sku, Integer quantity, Integer ttlSeconds) {}

    private static boolean validSku(String sku) {
        return sku != null && !sku.equals(".") && !sku.equals("..") && sku.matches("[A-Za-z0-9._-]{1,64}");
    }

    private static UUID reservationId(String value) {
        // UUID.fromString alone accepts shortened groups such as 1-2-3-4-5.
        if (!value.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw Failure.invalid("INVALID_REQUEST");
        }
        return UUID.fromString(value);
    }

    @GetMapping("/stock/{sku}")
    InventoryService.Stock stock(@PathVariable String sku) {
        if (!validSku(sku)) throw Failure.invalid("INVALID_SKU");
        return service.stock(sku);
    }

    @PostMapping("/reservations")
    ResponseEntity<InventoryService.Reservation> create(@RequestHeader("Idempotency-Key") String key, @RequestBody Hold hold) {
        if (!key.matches("[A-Za-z0-9._-]{1,64}")) throw Failure.invalid("INVALID_KEY");
        String sku = hold.sku() == null ? null : hold.sku().textValue();
        if (!validSku(sku)
                || hold.quantity() == null || hold.quantity() < 1 || hold.quantity() > 10000
                || hold.ttlSeconds() == null || hold.ttlSeconds() < 1 || hold.ttlSeconds() > 3600) {
            throw Failure.invalid("INVALID_RESERVATION");
        }
        var result = service.reserve(key, sku, hold.quantity(), hold.ttlSeconds());
        return result.created() ? ResponseEntity.created(URI.create("/api/reservations/" + result.reservation().id())).body(result.reservation())
                : ResponseEntity.ok(result.reservation());
    }

    @GetMapping("/reservations/{id}")
    InventoryService.Reservation find(@PathVariable String id) {
        return service.read(reservationId(id));
    }

    @PostMapping("/reservations/{id}/confirm")
    InventoryService.Reservation confirm(@PathVariable String id) {
        return service.act(reservationId(id), InventoryService.State.CONFIRMED);
    }

    @PostMapping("/reservations/{id}/cancel")
    InventoryService.Reservation cancel(@PathVariable String id) {
        return service.act(reservationId(id), InventoryService.State.CANCELLED);
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<Map<String, String>> failure(Failure ex) {
        return ResponseEntity.status(ex.status).body(Map.of("code", ex.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    ResponseEntity<Map<String, String>> malformed() {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST"));
    }
}
