package com.financeflow.controller;

import com.financeflow.dto.TransactionRequest;
import com.financeflow.entity.Transaction;
import com.financeflow.facade.TransactionFacade;
import com.financeflow.service.TransactionService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.util.MultiValueMap;

import java.util.List;

@RestController
@RequestMapping("/transactions")
public class TransactionController {

    private final TransactionFacade facade;
    private final TransactionService service;

    public TransactionController(
            TransactionFacade facade,
            TransactionService service
    ) {
        this.facade = facade;
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<Transaction> create(
            @Valid @RequestBody TransactionRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var result = facade.register(request, key);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(result.transaction());
    }

    @GetMapping
    public ResponseEntity<List<Transaction>> statement(@RequestParam MultiValueMap<String, String> params) {
        int page = number(params, "page", 0);
        int size = number(params, "size", 50);
        if (size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Use de 1 a 100 itens e uma página dentro do intervalo permitido.");
        }
        var statement = service.statement(page, size);
        return ResponseEntity.ok()
                .header("X-Page", Integer.toString(page))
                .header("X-Page-Size", Integer.toString(size))
                .header("X-Has-Next", Boolean.toString(statement.hasNext()))
                .body(statement.getContent());
    }

    private static int number(MultiValueMap<String, String> params, String name, int fallback) {
        List<String> values = params.get(name);
        if (values == null) return fallback;
        if (values.size() == 1 && values.get(0) != null && values.get(0).matches("[0-9]{1,10}")) {
            long value = Long.parseLong(values.get(0));
            if (value <= Integer.MAX_VALUE) return (int) value;
        }
        throw new IllegalArgumentException("Informe um único inteiro não negativo em " + name + ".");
    }

    @GetMapping("/{id}")
    public Transaction findById(@PathVariable Long id) {
        return service.findById(id);
    }
}
