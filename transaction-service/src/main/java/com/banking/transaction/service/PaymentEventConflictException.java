package com.banking.transaction.service;

public class PaymentEventConflictException extends IllegalStateException {
    public PaymentEventConflictException() {
        super("Payment event conflicts with its existing ledger entry");
    }
}
