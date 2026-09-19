package com.hmdp.purchase;

import java.util.UUID;

public record PurchaseMessage(int schemaVersion, String requestId, long userId, long voucherId,
                              long admittedAt, long epoch) {
    public PurchaseMessage(int schemaVersion,String requestId,long userId,long voucherId,long admittedAt) {
        this(schemaVersion,requestId,userId,voucherId,admittedAt,1);
    }
    public void validate() {
        if (schemaVersion != 2 || epoch <= 0 || userId <= 0 || voucherId <= 0 || admittedAt <= 0
                || requestId == null || !UUID.fromString(requestId).toString().equals(requestId))
            throw new IllegalArgumentException("Invalid reservation purchase message");
    }
}
