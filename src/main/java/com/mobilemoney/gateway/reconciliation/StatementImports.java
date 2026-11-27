package com.mobilemoney.gateway.reconciliation;

import java.time.LocalDate;

import org.springframework.stereotype.Service;

import com.mobilemoney.gateway.provider.ProviderCode;

/** Reads a provider's CSV export in its configured layout ({@link StatementFormats}) and imports it. */
@Service
public class StatementImports {

    private final ProviderStatements statements;
    private final StatementFormats formats;

    public StatementImports(ProviderStatements statements, StatementFormats formats) {
        this.statements = statements;
        this.formats = formats;
    }

    public ProviderStatements.Imported csv(ProviderCode provider, LocalDate periodFrom, LocalDate periodTo,
                                           long openingBalance, long closingBalance, String csv, String fileName,
                                           String by) {
        var lines = StatementCsv.read(csv, formats.forProvider(provider));
        return statements.importStatement(new ProviderStatements.NewStatement(provider, periodFrom, periodTo, "UGX",
                openingBalance, closingBalance, lines, "CSV", fileName), by);
    }
}
