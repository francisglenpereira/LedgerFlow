package com.ledgerflow.payment;

import com.ledgerflow.common.Idempotency;
import com.ledgerflow.common.Money;
import com.ledgerflow.identity.Caller;
import com.ledgerflow.payment.PaymentService.Payment;
import com.ledgerflow.payment.PaymentService.Refund;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
class PaymentController {
    private static final String KEY = "Idempotency-Key";

    private final PaymentService payments;
    private final Idempotency idempotency;

    PaymentController(PaymentService payments, Idempotency idempotency) {
        this.payments = payments;
        this.idempotency = idempotency;
    }

    record Create(@NotNull UUID merchantId, @NotNull @Min(1) @Max(Money.MAX) Long amountMinor,
                  @NotNull @Pattern(regexp = "INR") String currency) {}

    record RefundRequest(@NotNull @Min(1) @Max(Money.MAX) Long amountMinor, @NotBlank @Size(max = 200) String reason) {}

    @PostMapping
    @PreAuthorize("hasRole('CUSTOMER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Payment create(@Valid @RequestBody Create body, @RequestHeader(value = KEY, required = false) String key,
            Authentication auth) {
        Caller c = Caller.of(auth);
        return idempotency.execute(c.id(), "CREATE_PAYMENT", key, body, Payment.class,
                () -> payments.create(c, body.merchantId(), body.amountMinor()));
    }

    @PostMapping("/{id}/authorize")
    @PreAuthorize("hasRole('CUSTOMER')")
    public Payment authorize(@PathVariable UUID id, @RequestHeader(value = KEY, required = false) String key,
            Authentication auth) {
        Caller c = Caller.of(auth);
        return idempotency.execute(c.id(), "AUTHORIZE:" + id, key, Map.of(), Payment.class,
                () -> payments.authorize(c, id));
    }

    @PostMapping("/{id}/capture")
    @PreAuthorize("hasRole('MERCHANT')")
    public Payment capture(@PathVariable UUID id, @RequestHeader(value = KEY, required = false) String key,
            Authentication auth) {
        Caller c = Caller.of(auth);
        return idempotency.execute(c.id(), "CAPTURE:" + id, key, Map.of(), Payment.class,
                () -> payments.capture(c, id));
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasAnyRole('CUSTOMER','MERCHANT')")
    public Payment cancel(@PathVariable UUID id, @RequestHeader(value = KEY, required = false) String key,
            Authentication auth) {
        Caller c = Caller.of(auth);
        return idempotency.execute(c.id(), "CANCEL:" + id, key, Map.of(), Payment.class,
                () -> payments.cancel(c, id));
    }

    @PostMapping("/{id}/refunds")
    @PreAuthorize("hasRole('MERCHANT')")
    @ResponseStatus(HttpStatus.CREATED)
    public Refund refund(@PathVariable UUID id, @Valid @RequestBody RefundRequest body,
            @RequestHeader(value = KEY, required = false) String key, Authentication auth) {
        Caller c = Caller.of(auth);
        return idempotency.execute(c.id(), "REFUND:" + id, key, body, Refund.class,
                () -> payments.refund(c, id, body.amountMinor(), body.reason()));
    }

    @GetMapping("/{id}")
    public Payment get(@PathVariable UUID id, Authentication auth) {
        return payments.get(Caller.of(auth), id);
    }

    @GetMapping
    public List<Payment> list(@RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset,
            Authentication auth) {
        return payments.list(Caller.of(auth), status, limit, offset);
    }
}
