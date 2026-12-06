package com.banking.transaction.service;

public class MalformedPaymentEventException extends IllegalArgumentException {
    public MalformedPaymentEventException(String reason) {
        super("Invalid payment event: " + reason);
    }
}
