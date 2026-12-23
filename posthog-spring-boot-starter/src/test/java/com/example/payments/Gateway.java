package com.example.payments;

/** Code of the same company in a package that Spring Boot doesn't scan. */
public final class Gateway {

    private Gateway() {}

    public static void charge() {
        throw new IllegalStateException("checkout failed");
    }
}
