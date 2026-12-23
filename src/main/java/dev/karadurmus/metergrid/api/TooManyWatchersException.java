package dev.karadurmus.metergrid.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.ErrorResponseException;

public class TooManyWatchersException extends ErrorResponseException {

    TooManyWatchersException() {
        super(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
