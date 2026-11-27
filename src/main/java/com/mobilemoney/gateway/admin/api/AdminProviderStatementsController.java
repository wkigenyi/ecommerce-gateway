package com.mobilemoney.gateway.admin.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.reconciliation.ProviderStatements;
import com.mobilemoney.gateway.reconciliation.StatementImports;

/**
 * MTN and Airtel statements of the platform's collection wallets, imported by an admin (docs/accounting-design.md
 * section 7): as JSON, or as the provider's CSV export (layout in {@code gateway.statements}). Also served to the web
 * UI under {@code /api/ui/admin/...}.
 */
@RestController
class AdminProviderStatementsController {

    private static final int MAX_LIST = 500;
    private static final long MAX_FILE = 5 * 1024 * 1024;

    record LineRequest(@NotBlank @Size(max = 128) String transactionId, @Size(max = 128) String externalId,
                       @NotNull ProviderStatements.Kind kind, @NotNull @Min(0) Long amount, @Min(0) Long fee,
                       @NotNull Instant occurredAt, @Size(max = 300) String description) {}

    record StatementRequest(@NotNull ProviderCode provider, @NotNull LocalDate periodFrom, @NotNull LocalDate periodTo,
                            @NotNull Long openingBalance, @NotNull Long closingBalance,
                            @NotNull List<@Valid LineRequest> lines) {}

    record StatementList(List<ProviderStatements.Statement> items) {}

    private final ProviderStatements statements;
    private final StatementImports imports;

    AdminProviderStatementsController(ProviderStatements statements, StatementImports imports) {
        this.statements = statements;
        this.imports = imports;
    }

    @PostMapping(value = {"/api/admin/provider-statements", "/api/ui/admin/provider-statements"},
            consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ProviderStatements.Imported importJson(@Valid @RequestBody StatementRequest req, Principal who) {
        return statements.importStatement(new ProviderStatements.NewStatement(req.provider(), req.periodFrom(),
                req.periodTo(), "UGX", req.openingBalance(), req.closingBalance(),
                req.lines().stream().map(l -> new ProviderStatements.NewLine(l.transactionId(), l.externalId(),
                        l.kind(), l.amount(), l.fee() == null ? 0 : l.fee(), l.occurredAt(), l.description())).toList(),
                "JSON", null), who.getName());
    }

    /** The provider's CSV export, with the period and balances the statement shows. */
    @PostMapping(value = {"/api/admin/provider-statements/csv", "/api/ui/admin/provider-statements/csv"},
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ProviderStatements.Imported importCsv(@RequestPart("file") MultipartFile file,
                                          @RequestParam ProviderCode provider,
                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodFrom,
                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodTo,
                                          @RequestParam long openingBalance, @RequestParam long closingBalance,
                                          Principal who) throws IOException {
        if (file.isEmpty() || file.getSize() > MAX_FILE) {
            throw ApiException.forField(ErrorCode.VALIDATION_FAILED, "file", "A CSV file of at most 5 MB is required");
        }
        return imports.csv(provider, periodFrom, periodTo, openingBalance, closingBalance,
                new String(file.getBytes(), StandardCharsets.UTF_8), file.getOriginalFilename(), who.getName());
    }

    @GetMapping({"/api/admin/provider-statements", "/api/ui/admin/provider-statements"})
    StatementList list() {
        return new StatementList(statements.list(MAX_LIST));
    }

    /** With its lines and the payment each one matched. */
    @GetMapping({"/api/admin/provider-statements/{id}", "/api/ui/admin/provider-statements/{id}"})
    ProviderStatements.Statement get(@PathVariable UUID id) {
        return statements.byId(id);
    }
}
