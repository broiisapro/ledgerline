package dev.ledgerline.sim.http;

import dev.ledgerline.sim.http.SimApiDtos.ErrorDto;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Turns the sim's caller errors into small {@code {code, detail}} JSON bodies. */
@RestControllerAdvice
class SimExceptionHandler {

    @ExceptionHandler(SimApiException.class)
    ResponseEntity<ErrorDto> handle(SimApiException failure) {
        return ResponseEntity.status(failure.status())
                .body(new ErrorDto(failure.code(), failure.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ErrorDto> handle(IllegalArgumentException failure) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorDto("invalid_request", failure.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorDto> handle(HttpMessageNotReadableException failure) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorDto("invalid_request", "the request body is not valid JSON for this endpoint"));
    }
}
