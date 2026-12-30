package com.mobilemoney.gateway.messaging;

import java.util.UUID;

/** Makes the file an email carries, at the moment it is sent. */
public interface MessageAttachments {

    record Attachment(String fileName, String contentType, byte[] content) {}

    Attachment forInvoice(UUID invoiceId);
}
