package dev.portfolio.inventory;

import org.springframework.http.HttpStatus;

class Failure extends RuntimeException {
    final HttpStatus status;

    private Failure(HttpStatus status, String code) {
        super(code);
        this.status = status;
    }

    static Failure missing(String code) { return new Failure(HttpStatus.NOT_FOUND, code); }
    static Failure conflict(String code) { return new Failure(HttpStatus.CONFLICT, code); }
    static Failure invalid(String code) { return new Failure(HttpStatus.BAD_REQUEST, code); }
}
