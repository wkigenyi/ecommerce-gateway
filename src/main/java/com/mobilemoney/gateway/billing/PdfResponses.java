package com.mobilemoney.gateway.billing;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** An invoice's PDF as an HTTP response, never cached: payments change it. */
public final class PdfResponses {

    private PdfResponses() {}

    public static ResponseEntity<byte[]> of(InvoiceDocuments documents, InvoiceDocuments.Document d,
                                            boolean download) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, (download ? ContentDisposition.attachment()
                        : ContentDisposition.inline()).filename(d.fileName()).build().toString())
                .body(documents.pdf(d));
    }
}
